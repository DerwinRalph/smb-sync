package com.example.smbsync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Builds and reads small MP4-shaped files. */
object Mp4 {
    fun b(type: String, text: String) = VideoInfo.box(type, listOf(text.toByteArray()))
    fun b(type: String, vararg kids: ByteArray) = VideoInfo.box(type, kids.toList())
    fun file(vararg boxes: ByteArray) = boxes.fold(b("ftyp", "isom")) { a, x -> a + x }
    private fun trak(kind: String, vararg extra: ByteArray) = b("trak", b("tkhd", "t"), b("mdia", b("hdlr", "\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000$kind....")), *extra)
    fun moov(udta: List<ByteArray>, meta: ByteArray?, trackMeta: ByteArray? = null) = b(
        "moov", b("mvhd", "time"), trak("soun"), if (trackMeta == null) trak("vide") else trak("vide", trackMeta),
        VideoInfo.box("udta", udta), *listOfNotNull(meta).toTypedArray(),
    )
    fun top(f: File) = VideoInfo.children(f.readBytes(), 0)
    private fun moovOf(f: File) = VideoInfo.children(top(f).single { it.type == "moov" }.raw, 8)
    fun udta(f: File) = VideoInfo.children(moovOf(f).single { it.type == "udta" }.raw, 8).map { it.type }
    fun kids(f: File) = moovOf(f).map { it.type }
    fun videoTrack(f: File) = VideoInfo.children(moovOf(f).filter { it.type == "trak" }[1].raw, 8).map { it.type }
    fun text(f: File) = String(f.readBytes(), Charsets.ISO_8859_1)
}

class VideoInfoTest {
    private fun tmp(b: ByteArray) = File.createTempFile("vinfo", ".mp4").apply { writeBytes(b); deleteOnExit() }
    private fun info(f: File) = FileBytes(f).use { VideoInfo.of(it) }

    @Test
    fun movesInfoWithoutMovingPictureData() {
        val orig = tmp(Mp4.file(Mp4.b("mdat", "big"), Mp4.moov(listOf(Mp4.b("auth", "S25"), Mp4.b("smta", "SM-S931B")), Mp4.b("meta", "fps"), Mp4.b("meta", "lens"))))
        val data = Mp4.file(Mp4.moov(listOf(Mp4.b("loci", "earth")), null), Mp4.b("mdat", "small"))
        val copy = tmp(data)
        assertTrue(info(orig)!!.putInto(copy))
        assertEquals(listOf("ftyp", "free", "mdat", "moov"), Mp4.top(copy).map { it.type })
        assertEquals(listOf("mvhd", "trak", "trak", "udta", "meta"), Mp4.kids(copy))
        assertEquals(listOf("auth", "smta", "loci"), Mp4.udta(copy))
        assertEquals(listOf("tkhd", "mdia", "meta"), Mp4.videoTrack(copy)) // the iPhone's lens info
        // Everything after the old moov is where it was, so the tracks' offsets still point at it.
        val at = String(data, Charsets.ISO_8859_1).indexOf("mdat")
        assertArrayEquals(data.copyOfRange(at, data.size), copy.readBytes().copyOfRange(at, data.size))
        val once = copy.readBytes()
        assertFalse(info(orig)!!.putInto(copy)) // doing it again changes nothing
        assertArrayEquals(once, copy.readBytes())
    }

    @Test
    fun nothingToDoOrNotAVideo() {
        assertNull(info(tmp("just some text, not a video at all".toByteArray())))
        val plain = tmp(Mp4.file(Mp4.b("moov", Mp4.b("mvhd", "x"))))
        val copy = tmp(Mp4.file(Mp4.moov(emptyList(), null)))
        assertFalse(info(plain)!!.putInto(copy))
        val junk = tmp("not a video, but long enough to look".toByteArray())
        val before = junk.readBytes()
        val some = info(tmp(Mp4.file(Mp4.moov(listOf(Mp4.b("auth", "S25")), null))))!!
        assertTrue(runCatching { some.putInto(junk) }.isFailure)
        assertArrayEquals(before, junk.readBytes())
    }

    /** With real files: VINFO_DIR holds pairs "orig_NAME" and "copy_NAME"; writes "out_NAME" for a look with ffprobe. */
    @Test
    fun realFiles() {
        val dir = System.getenv("VINFO_DIR")?.let(::File)
        assumeTrue(dir != null)
        dir!!.listFiles()!!.filter { it.name.startsWith("copy_") }.forEach { c ->
            val name = c.name.removePrefix("copy_")
            val out = c.copyTo(File(dir, "out_$name"), true)
            assertTrue(name, info(File(dir, "orig_$name"))!!.putInto(out))
        }
    }
}
