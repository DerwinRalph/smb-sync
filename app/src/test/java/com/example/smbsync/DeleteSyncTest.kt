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

/** A PC folder on disk. Photos may only be moved into .smbsync/deleted; only app files may be deleted. */
private class DelPc(private val dir: File) : Remote {
    override var isConnected = false
    var failList = false
    private fun f(rel: String) = if (rel.isEmpty()) dir else File(dir, rel)
    override fun connect() { isConnected = true }
    override fun baseExists() = dir.isDirectory
    override fun list(relDir: String): List<Meta> {
        if (failList) throw java.io.IOException("network")
        val d = f(relDir)
        if (!d.isDirectory) throw java.io.FileNotFoundException(relDir)
        return d.listFiles()!!.map { Meta(if (relDir.isEmpty()) it.name else "$relDir/${it.name}", it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified()) }
    }
    override fun stat(rel: String): Meta {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        return Meta(rel, false, f(rel).length(), f(rel).lastModified())
    }
    override fun mkdirs(relDir: String) { f(relDir).mkdirs() }
    override fun download(rel: String, out: OutputStream, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!f(rel).exists()) throw java.io.FileNotFoundException(rel)
        out.write(f(rel).readBytes())
    }
    override fun upload(rel: String, input: InputStream, mtime: Long, onBytes: (Long) -> Unit, stopped: () -> Boolean) {
        if (!rel.startsWith(".smbsync/")) throw AssertionError("only app files may be written ($rel)")
        f(rel).parentFile!!.mkdirs()
        f(rel).writeBytes(input.readBytes())
    }
    override fun deleteFile(rel: String) {
        if (!rel.startsWith(".smbsync/")) throw AssertionError("photos must be moved to the trash, not deleted ($rel)")
        if (!f(rel).delete()) throw java.io.FileNotFoundException(rel)
    }
    override fun deleteEmptyDir(rel: String) = throw AssertionError("no folder deletes")
    override fun move(from: String, to: String) {
        if (!to.startsWith("$PC_TRASH/")) throw AssertionError("moves only go to the trash ($to)")
        if (f(to).exists()) throw AssertionError("move over an existing file")
        f(to).parentFile!!.mkdirs()
        if (!f(from).renameTo(f(to))) throw java.io.IOException("move failed")
    }
    override fun close() { isConnected = false }
}

class DeleteSyncTest {
    private lateinit var tmp: File
    private lateinit var phone: File
    private lateinit var pcDir: File
    private lateinit var pc: DelPc
    private lateinit var state: File
    private lateinit var trash: SwapTrash
    private val old = 1_700_000_000_000L
    private var clock = old + 3_600_000

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("deletesync").toFile()
        phone = File(tmp, "phone").apply { mkdirs() }
        pcDir = File(tmp, "pc").apply { mkdirs() }
        pc = DelPc(pcDir)
        state = File(tmp, "state.tsv")
        trash = SwapTrash(File(phone, ".SMBSyncTrash/Deleted"))
    }

    @After
    fun tearDown() { tmp.deleteRecursively() }

    /** A file on both sides that the backup knows about. */
    private fun both(rel: String, text: String = "photo $rel", target: String = rel) {
        File(phone, rel).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(old) }
        File(pcDir, target).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(old) }
        state.appendText("$rel\t${text.length}\t$old\t$target\n")
    }

    private fun sync(allowMany: Boolean = false, keepDays: Int = 30, swapped: (String, Long, Long) -> Boolean = { _, _, _ -> false }) =
        DeleteSync(phone, pc, state, trash, now = { clock }, keepMs = keepDays * 86_400_000L, allowMany = allowMany, swapped = swapped).run()

    private fun stateRels() = state.readLines().map { it.substringBefore('\t') }.toSet()

    @Test
    fun deletedOnPhoneMovesPcFileToPcTrash() {
        both("Camera/a.jpg"); both("Camera/b.jpg"); both("Camera/c.jpg")
        File(phone, "Camera/a.jpg").delete()
        val r = sync()
        assertEquals(1, r.onPc)
        assertFalse(File(pcDir, "Camera/a.jpg").exists())
        assertTrue(File(pcDir, "$PC_TRASH/Camera/a.jpg").exists())
        assertTrue(File(pcDir, "Camera/b.jpg").exists())
        assertEquals(setOf("Camera/b.jpg", "Camera/c.jpg"), stateRels())
        assertTrue(File(pcDir, PC_TRASH_LIST).readText().startsWith("$PC_TRASH/Camera/a.jpg\t"))
    }

    @Test
    fun deletedOnPcMovesPhoneFileToPhoneTrash() {
        both("Camera/a.jpg"); both("Camera/b.jpg"); both("Camera/c.jpg")
        File(pcDir, "Camera/b.jpg").delete()
        val r = sync()
        assertEquals(1, r.onPhone)
        assertFalse(File(phone, "Camera/b.jpg").exists())
        assertEquals(1, trash.items().size)
        assertEquals(setOf("Camera/a.jpg", "Camera/c.jpg"), stateRels())
    }

    @Test
    fun wholeFolderDeletedOnPcDeletesItOnPhone() {
        both("Trip/a.jpg"); both("Trip/b.jpg"); both("Camera/c.jpg"); both("Camera/d.jpg"); both("Camera/e.jpg")
        File(pcDir, "Trip").deleteRecursively()
        assertEquals(2, sync().onPhone)
        assertFalse(File(phone, "Trip/a.jpg").exists())
        assertTrue(File(phone, "Camera/c.jpg").exists())
    }

    @Test
    fun pcUnreadableDeletesNothing() {
        both("Camera/a.jpg"); both("Camera/b.jpg")
        File(pcDir, "Camera/a.jpg").delete()
        pc.failList = true
        val r = sync()
        assertEquals(0, r.onPhone + r.onPc)
        assertTrue(File(phone, "Camera/a.jpg").exists())
        assertEquals(setOf("Camera/a.jpg", "Camera/b.jpg"), stateRels())
    }

    @Test
    fun emptyPhoneFolderDeletesNothing() {
        both("a.jpg"); both("b.jpg")
        File(phone, "a.jpg").delete(); File(phone, "b.jpg").delete()
        val r = sync(allowMany = true)
        assertEquals(0, r.onPc)
        assertTrue(File(pcDir, "a.jpg").exists())
    }

    @Test
    fun manyAtOnceIsHeldUntilConfirmed() {
        for (i in 1..30) both("Camera/$i.jpg")
        for (i in 1..20) File(phone, "Camera/$i.jpg").delete()
        val r = sync()
        assertEquals(20, r.held)
        assertEquals(0, r.onPc)
        assertTrue(File(pcDir, "Camera/1.jpg").exists())
        val ok = sync(allowMany = true)
        assertEquals(20, ok.onPc)
        assertFalse(File(pcDir, "Camera/1.jpg").exists())
    }

    @Test
    fun changedFilesAreKeptNotDeleted() {
        both("Camera/a.jpg"); both("Camera/b.jpg"); both("Camera/c.jpg")
        // Deleted on the phone, but the PC copy was edited since: keep it.
        File(phone, "Camera/a.jpg").delete()
        File(pcDir, "Camera/a.jpg").writeText("edited on the PC, longer")
        // Deleted on the PC, but the phone file was edited since: keep it (the backup copies it again).
        File(pcDir, "Camera/b.jpg").delete()
        File(phone, "Camera/b.jpg").apply { writeText("edited on the phone"); setLastModified(old + 5000) }
        val r = sync()
        assertEquals(0, r.onPc + r.onPhone)
        assertTrue(File(pcDir, "Camera/a.jpg").exists())
        assertTrue(File(phone, "Camera/b.jpg").exists())
        assertEquals(setOf("Camera/c.jpg"), stateRels())
    }

    @Test
    fun swappedCopyIsDeletedWhenPcOriginalIsDeleted() {
        both("Camera/v.mp4", "big original video"); both("Camera/x.jpg"); both("Camera/y.jpg")
        File(phone, "Camera/v.mp4").apply { writeText("small copy"); setLastModified(old + 9000) }
        File(pcDir, "Camera/v.mp4").delete()
        val r = sync(swapped = { rel, _, mtime -> rel == "Camera/v.mp4" && mtime == old + 9000 })
        assertEquals(1, r.onPhone)
        assertFalse(File(phone, "Camera/v.mp4").exists())
    }

    @Test
    fun usesRenamedPcTarget() {
        both("Camera/a.jpg", target = "Camera/a (2).jpg"); both("Camera/b.jpg"); both("Camera/c.jpg")
        File(phone, "Camera/a.jpg").delete()
        assertEquals(1, sync().onPc)
        assertTrue(File(pcDir, "$PC_TRASH/Camera/a (2).jpg").exists())
    }

    @Test
    fun pcTrashIsEmptiedAfterKeepTimeAndOnlyThen() {
        both("a.jpg"); both("b.jpg"); both("c.jpg")
        File(phone, "a.jpg").delete()
        sync(keepDays = 7)
        clock += 6 * 86_400_000L
        sync(keepDays = 7)
        assertTrue(File(pcDir, "$PC_TRASH/a.jpg").exists())
        clock += 2 * 86_400_000L
        sync(keepDays = 7)
        assertFalse(File(pcDir, "$PC_TRASH/a.jpg").exists())
        assertEquals("", File(pcDir, PC_TRASH_LIST).readText())
    }

    @Test
    fun sameNameInPcTrashGetsANewName() {
        both("a.jpg"); both("b.jpg"); both("c.jpg")
        File(pcDir, "$PC_TRASH/a.jpg").apply { parentFile!!.mkdirs(); writeText("older") }
        File(phone, "a.jpg").delete()
        assertEquals(1, sync().onPc)
        assertEquals("older", File(pcDir, "$PC_TRASH/a.jpg").readText())
        assertTrue(File(pcDir, "$PC_TRASH/a ($clock).jpg").exists())
    }
}
