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

/** A PC folder on disk, with a connection that can drop. */
private class CrashPc(val dir: File) : Remote {
    override var isConnected = false
    var dropAfterUploads = Int.MAX_VALUE
    var dropOnMove = false
    var tries = 0
    private fun lost(): Nothing = throw RuntimeException("DiskShare has already been closed")
    private fun f(rel: String) = if (rel.isEmpty()) dir else File(dir, rel)
    override fun connect() { isConnected = true }
    override fun baseExists() = dir.isDirectory
    override fun list(relDir: String) = (f(relDir).listFiles() ?: throw java.io.FileNotFoundException(relDir)).map {
        Meta(if (relDir.isEmpty()) it.name else "$relDir/${it.name}", it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified())
    }
    override fun stat(rel: String) = f(rel).let { if (!it.exists()) throw java.io.FileNotFoundException(rel); Meta(rel, it.isDirectory, it.length(), it.lastModified()) }
    override fun mkdirs(relDir: String) { f(relDir).mkdirs() }
    override fun download(rel: String, out: OutputStream, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        out.write(f(rel).readBytes())
    }
    override fun upload(rel: String, input: InputStream, mtime: Long, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!rel.startsWith(APP_DIR) && ++tries > dropAfterUploads) lost()
        f(rel).parentFile!!.mkdirs(); f(rel).writeBytes(input.readBytes()); f(rel).setLastModified(mtime)
    }
    override fun deleteFile(rel: String) { if (!f(rel).delete()) throw java.io.FileNotFoundException(rel) }
    override fun deleteEmptyDir(rel: String) { f(rel).delete() }
    override fun move(from: String, to: String) {
        if (dropOnMove) lost()
        if (f(to).exists()) throw java.io.IOException("exists")
        if (!f(from).renameTo(f(to))) throw java.io.IOException("move failed")
    }
    override fun open(rel: String): Bytes = FileBytes(f(rel))
    override fun close() { isConnected = false }
}

/** Whole backup runs around things going wrong: restores, folder changes, crashes and dropped connections. */
class CrashAndRestoreTest {
    private lateinit var tmp: File
    private lateinit var phone: File
    private lateinit var pcDir: File
    private lateinit var pc: CrashPc
    private lateinit var state: File
    private lateinit var ledger: SwapLedger
    private lateinit var trash: SwapTrash
    private val log = ArrayList<String>()
    private val t0 = 1_700_000_000_000L
    private val movie = "ORIGINAL BIG VIDEO"

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("crash").toFile()
        phone = File(tmp, "phone").apply { mkdirs() }
        usePc("pc")
        state = File(tmp, "state.tsv")
        ledger = SwapLedger(File(tmp, "swapped.tsv"))
        trash = SwapTrash(File(tmp, "trash"))
    }

    @After
    fun tearDown() { tmp.deleteRecursively() }

    private fun usePc(name: String) { pcDir = File(tmp, name).apply { mkdirs() }; pc = CrashPc(pcDir) }
    private fun put(rel: String, text: String, at: Long = t0) = File(phone, rel).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(at) }
    private fun files(root: File) = root.walkTopDown().filter { it.isFile && ".smbsync" !in it.path }.map { it.relativeTo(root).invariantSeparatorsPath }.sorted().toList()

    /** One backup run, in the order the app does it. */
    private fun run(deletions: Boolean = true, allowMany: Boolean = false): BackupResult {
        pc.connect()
        val add = { t: LogType, m: String, _: Long -> log += "$t $m"; Unit }
        val follow = FollowMoves(phone, pc, state, ledger, deletions, add)
        val m = follow.run()
        fun mine(r: String, s: Long, t: Long) = ledger.all()[r]?.let { it.copySize == s && it.copyMtime == t } ?: false
        if (deletions) DeleteSync(phone, pc, state, trash, add, swapped = ::mine, unsure = m.unsure, moves = follow, allowMany = allowMany).run()
        return PhotoBackup(phone, pc, state, add, swapped = { r, s, t -> r !in m.notBackedUp && mine(r, s, t) }).run()
    }

    private fun shrunk(rel: String, small: String = "small") {
        val size = File(phone, rel).length()
        put(rel, small)
        ledger.add(SwapLedger.Swap(rel, small.length.toLong(), t0, size, 1))
    }

    @Test
    fun aShrunkVideoRestoredFromTheGalleryTrash_staysAndIsBackedUp() {
        put("Camera/a.jpg", "photo"); put("Camera/v.mp4", movie); run(); shrunk("Camera/v.mp4"); run()
        val video = File(phone, "Camera/v.mp4"); val gone = File(phone, "Camera/.trashed-1-v.mp4")
        assertTrue(video.renameTo(gone)); run()
        assertEquals(listOf("Camera/a.jpg"), files(pcDir))
        assertTrue(gone.renameTo(video)); run(); run()
        assertEquals("small", video.readText())
        assertEquals("small", File(pcDir, "Camera/v.mp4").readText())
        assertTrue(shrinkLeft(phone, state, emptyMap(), 0, t0 * 2, ledger.all()).waiting.isEmpty()) // nothing to wait for
        // And from then on it is an ordinary file: deleting it on the PC deletes it here.
        File(pcDir, "Camera/v.mp4").delete(); run()
        assertFalse(video.exists())
    }

    @Test
    fun aNewPcFolder_getsTheShrunkVideosToo_andNothingIsDeleted() {
        for (deletions in listOf(true, false)) {
            tearDown(); setUp()
            put("Camera/a.jpg", "photo"); put("Camera/v.mp4", movie); run(deletions); shrunk("Camera/v.mp4"); run(deletions)
            val all = files(phone)
            usePc("other"); state.delete()
            repeat(3) { run(deletions) }
            assertEquals(all, files(phone)); assertEquals(all, files(pcDir))
            // Back to the first folder: the originals there are recognised again.
            usePc("pc"); state.delete()
            repeat(2) { assertEquals(0, run(deletions).sent) }
            assertEquals(all, files(phone)); assertEquals(movie, File(pcDir, "Camera/v.mp4").readText())
        }
    }

    @Test
    fun aPcFolderWithNothingLeft_asksFirst() {
        for (n in listOf(1, 12)) {
            tearDown(); setUp()
            for (i in 1..n) put("Camera/$i.jpg", "photo $i"); run()
            pcDir.deleteRecursively(); pcDir.mkdirs()
            repeat(2) { log.clear(); run(); assertEquals(Err.HELD, Problem.parse(log.first { it.startsWith("ERROR") }.removePrefix("ERROR "))!!.err) }
            assertEquals(n, files(phone).size)
            run(allowMany = true)
            assertEquals(0, files(phone).size)
        }
    }

    @Test
    fun namesWindowsCantKeep_areStoredUnderSafeOnes() {
        assertEquals("a.jpg", pcName("a.jpg")); assertEquals(" a b.jpg", pcName(" a b.jpg"))
        assertEquals("a.jpg", pcName("a.jpg ")); assertEquals("dot", pcName("dot.")); assertEquals("_CON.jpg", pcName("CON.jpg"))
        assertEquals("12_30.jpg", pcName("12:30.jpg")); assertEquals("Trip/x.jpg", pcPath("Trip /x.jpg")); assertEquals("console.jpg", pcName("console.jpg"))
        assertEquals(230, pcName("L".repeat(240) + ".jpg").length); assertTrue(pcName("L".repeat(240) + ".jpg").endsWith("L.jpg"))
        put("Camera/CON.jpg", "one"); put("Camera/b.jpg", "two")
        repeat(3) { run() }
        assertEquals(listOf("Camera/CON.jpg", "Camera/b.jpg"), files(phone))
        assertEquals(listOf("Camera/_CON.jpg", "Camera/b.jpg"), files(pcDir))
        File(phone, "Camera/CON.jpg").delete(); run()
        assertEquals(listOf("Camera/b.jpg"), files(pcDir))
    }

    @Test
    fun namesNotedByOlderVersions_areStillFoundOnThePc() {
        // 2.4 noted "x.jpg " while the PC kept "x.jpg".
        File(pcDir, "Camera").mkdirs(); File(pcDir, "Camera/x.jpg").writeText("x")
        assertEquals("Camera/x.jpg", PcListing(pc).file("Camera/x.jpg ")!!.path)
        assertEquals("Camera/x.jpg", PcListing(pc).file("Camera/ x.jpg.")?.path ?: PcListing(pc).file("Camera/ x.jpg")!!.path)
        assertEquals(null, PcListing(pc).file("Camera/y.jpg"))
    }

    @Test
    fun editedPhotos_arentCopiedAgainByEachRecheck() {
        put("Camera/a.jpg", "first"); run(false)
        put("Camera/a.jpg", "edited in Gallery", t0 + 9000); run(false)
        repeat(3) { state.delete(); assertEquals(0, run(false).sent) }
        assertEquals(listOf("Camera/a (2).jpg", "Camera/a.jpg"), files(pcDir))
        assertEquals("Camera/a (2).jpg", loadBackedUp(state)["Camera/a.jpg"]!!.target)
    }

    @Test
    fun sameNameAndSize_countsAsBackedUpOnlyIfItIsTheSamePhoto() {
        fun onPc(rel: String, text: String, at: Long) = File(pcDir, rel).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(at) }
        val raw = "R".repeat(300_000)
        put("Camera/other.DNG", raw); onPc("Camera/other.DNG", raw.replaceRange(150_000, 150_001, "x"), t0 - 99_999_999)
        put("Camera/same.DNG", raw); onPc("Camera/same.DNG", raw, t0 - 99_999_999) // copied by hand, date lost
        put("Camera/empty.jpg", ""); onPc("Camera/empty.jpg", "", 5000)
        assertEquals(1, run().sent)
        assertEquals(raw, File(pcDir, "Camera/other (2).DNG").readText())
        assertEquals(listOf("Camera/empty.jpg", "Camera/other (2).DNG", "Camera/other.DNG", "Camera/same.DNG"), files(pcDir))
        state.delete() // a recheck finds both again
        assertEquals(0, run().sent)
    }

    @Test
    fun aDroppedConnection_isOneProblem_andTheNextRunCarriesOn() {
        for (i in 1..30) put("Camera/$i.jpg", "photo $i")
        pc.dropAfterUploads = 2
        val e = runCatching { run() }.exceptionOrNull()!!
        assertEquals(Err.PC_UNREACHABLE, runErr(e))
        assertEquals(3, pc.tries)
        assertEquals(0, log.count { it.startsWith("ERROR") })
        pc.dropAfterUploads = Int.MAX_VALUE
        assertEquals(28, run().sent)
        assertTrue(lostConnection(RuntimeException("x", com.hierynomus.protocol.transport.TransportException("EOF"))))
        assertFalse(lostConnection(java.io.FileNotFoundException("x")))
    }

    @Test
    fun connectionLostWhileDeleting_leavesNothingUnlisted() {
        for (i in 1..4) put("Camera/$i.jpg", "photo $i"); run()
        File(phone, "Camera/1.jpg").delete(); pc.dropOnMove = true
        assertTrue(runCatching { run() }.isFailure)
        pc.dropOnMove = false; run()
        val held = File(pcDir, PC_TRASH).walkTopDown().filter { it.isFile }.map { it.relativeTo(pcDir).invariantSeparatorsPath }.toList()
        assertEquals(1, held.size)
        assertTrue(File(pcDir, PC_TRASH_LIST).readLines().any { it.startsWith(held[0] + "\t") })
    }

    @Test
    fun aHalfWrittenLine_costsOnlyItself() {
        val f = File(tmp, "swapped.tsv")
        ledger.add(SwapLedger.Swap("a.mp4", 1, t0, 9, 1)); f.appendText("b.mp4\t5\t1700")
        ledger.add(SwapLedger.Swap("c.mp4", 3, t0, 9, 1)); f.appendText("d.mp4\t5\t17000e.mp4\t7\t1\t99\t1\n")
        assertEquals(setOf("a.mp4", "c.mp4"), ledger.all().keys)
        put("x.jpg", "x"); state.writeText("old.jpg\t5"); run(false)
        assertTrue("x.jpg" in loadBackedUp(state))
    }

    // ---- closed while replacing a video

    private val small get() = File(phone, "Camera/.v.mp4.smbsync-new")

    /** The moment just before the small copy is written over the video. */
    private fun replacing(j: SwapJournal): File {
        val v = put("Camera/v.mp4", movie); small.writeText("small")
        val saved = trash.keepCopy(v, sha256(v), t0)
        j.replacing("Camera/v.mp4", small, v, saved, sha256(v), sha256(small), t0, movie.length.toLong())
        return v
    }

    @Test
    fun closedWhileReplacingAVideo_isPutRight() {
        val j = SwapJournal(File(tmp, "journal.tsv"))
        val add = { t: LogType, m: String, _: Long -> log += "$t $m"; Unit }
        for (cut in listOf("", "sma")) { // half written: the original comes back
            val v = replacing(j); v.writeText(cut)
            j.recover(trash, ledger, t0, add) {}
            assertEquals(movie, v.readText()); assertEquals(t0, v.lastModified())
            assertTrue(trash.items().isEmpty()); assertFalse(small.exists()); assertFalse(j.pending); assertTrue(ledger.all().isEmpty())
        }
        replacing(j) // not written yet
        j.recover(trash, ledger, t0, add) {}
        assertEquals(movie, File(phone, "Camera/v.mp4").readText()); assertTrue(trash.items().isEmpty())
        val v = replacing(j); v.writeText("small") // written, but not noted yet
        j.recover(trash, ledger, t0, add) {}
        assertEquals("small", v.readText()); assertTrue(ledger.isSwappedCopy("Camera/v.mp4", 5, t0)); assertEquals(1, trash.items().size)
        small.writeText("half"); j.fetching("Camera/v.mp4", small) // only fetching: the video wasn't touched
        j.recover(trash, ledger, t0, add) {}
        assertFalse(small.exists()); assertFalse(j.pending); assertEquals("small", v.readText())
        val d = replacing(j); d.delete() // deleted by the user since: not brought back
        j.recover(trash, ledger, t0, add) {}
        assertFalse(d.exists()); assertFalse(j.pending)
        assertEquals(0, log.count { it.startsWith("ERROR") })
    }

    @Test
    fun theTrashAlsoDropsCopiesThatNeverGotALine() {
        val v = put("v.mp4", movie); trash.keepCopy(v, sha256(v), t0)
        val dir = File(tmp, "trash"); File(dir, "${t0}_half.mp4").writeText("half"); File(dir, "Deleted").mkdirs(); File(dir, "note.txt").writeText("x")
        assertEquals(0, trash.empty(t0 + 1000, 5000))
        assertEquals(movie.length + 4L, trash.empty(t0 + 6000, 5000))
        assertEquals(setOf("Deleted", "note.txt", "index.tsv", ".nomedia"), dir.list()!!.toSet())
    }

    @Test
    fun aFolderPairLeavesOutNamesWindowsCantKeep() {
        put("CON.txt", "x"); put("ok.txt", "y")
        repeat(2) {
            SyncEngine(SyncPair(localPath = phone.path, syncDeletions = true), CrashPc(pcDir), File(tmp, "pair.tsv"), { t, m, _ -> log += "$t $m" }, {}, { false }).run()
        }
        assertTrue(File(phone, "CON.txt").exists()); assertEquals(listOf("ok.txt"), files(pcDir))
        assertTrue(log.any { it.contains(Err.BAD_NAME.code) })
    }
}
