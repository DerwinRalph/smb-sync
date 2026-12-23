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

    private fun i32(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())

    /** A `meta` box with these names and values, as iPhones write it. */
    private fun appleMeta(vararg kv: Pair<String, String>): ByteArray {
        val keys = VideoInfo.box("keys", listOf(ByteArray(4), i32(kv.size)) + kv.map { VideoInfo.box("mdta", listOf(it.first.toByteArray())) })
        val ilst = VideoInfo.box("ilst", kv.mapIndexed { i, it ->
            val data = VideoInfo.box("data", listOf(i32(1), i32(0), it.second.toByteArray()))
            i32(8 + data.size) + i32(i + 1) + data
        })
        return Mp4.b("meta", Mp4.b("hdlr", "........mdta"), keys, ilst)
    }

    private fun authOf(f: File) = Mp4.text(f).substringAfter("auth\u0000\u0000\u0000\u0000\u0015\u00c7", "").substringBefore('\u0000')

    @Test
    fun iphoneAndOtherCamerasGetTheirModelWhereGalleryLooks() {
        val meta = appleMeta("com.apple.quicktime.make" to "Apple", "com.apple.quicktime.model" to "iPhone 18 Pro", "com.apple.quicktime.software" to "27")
        fun small() = tmp(Mp4.file(Mp4.moov(listOf(Mp4.b("loci", "earth")), null), Mp4.b("mdat", "small")))
        val a = small()
        val orig = tmp(Mp4.file(Mp4.b("mdat", "big"), Mp4.moov(listOf(Mp4.b("\u00a9xyz", "+12")), meta)))
        assertTrue(info(orig)!!.putInto(a))
        assertEquals("iPhone 18 Pro", authOf(a))
        assertEquals(listOf("auth", "\u00a9xyz", "loci"), Mp4.udta(a))
        assertFalse(info(orig)!!.putInto(a))
        // The older QuickTime form (Canon, Nikon and others).
        val b = small()
        info(tmp(Mp4.file(Mp4.moov(listOf(Mp4.b("\u00a9mod", "\u0000\u0009\u0015\u0000EOS R6 II")), null))))!!.putInto(b)
        assertEquals("EOS R6 II", authOf(b))
        // A Samsung video already says it itself.
        val c = small()
        info(tmp(Mp4.file(Mp4.moov(listOf(Mp4.b("auth", "own")), meta))))!!.putInto(c)
        assertEquals(1, Mp4.udta(c).count { it == "auth" })
        assertEquals("", authOf(c))
    }

    @Test
    fun quickTimeOriginalMakesAQuickTimeCopy() {
        val moov = Mp4.moov(listOf(Mp4.b("\u00a9xyz", "+12")), appleMeta("com.apple.quicktime.model" to "iPhone 18 Pro"))
        val copy = tmp(Mp4.b("ftyp", "isom\u0000\u0000\u0002\u0000isomiso2mp41") + Mp4.moov(emptyList(), null) + Mp4.b("mdat", "small"))
        val size = copy.length()
        assertTrue(info(tmp(Mp4.b("ftyp", "qt  \u0000\u0000\u0000\u0000qt  ") + moov))!!.putInto(copy))
        assertEquals("qt  \u0000\u0000\u0000\u0000qt  qt  qt  ", Mp4.text(copy).substring(8, 28))
        assertTrue(copy.length() > size)
        assertFalse(info(tmp(Mp4.b("ftyp", "qt  \u0000\u0000\u0000\u0000qt  ") + moov))!!.putInto(copy))
        // An MP4 original leaves the copy an MP4.
        val mp4 = tmp(Mp4.b("ftyp", "isom\u0000\u0000\u0002\u0000isomiso2mp41") + Mp4.moov(emptyList(), null) + Mp4.b("mdat", "small"))
        assertTrue(info(tmp(Mp4.b("ftyp", "mp42\u0000\u0000\u0000\u0000isommp42") + moov))!!.putInto(mp4))
        assertEquals("isom", Mp4.text(mp4).substring(8, 12))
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
