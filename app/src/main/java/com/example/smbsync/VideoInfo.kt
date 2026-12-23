package com.example.smbsync

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/** A file that can be read in pieces, on the phone or on the PC. */
interface Bytes : Closeable {
    val size: Long
    /** Exactly [n] bytes from [off]. */
    fun read(off: Long, n: Int): ByteArray
}

class FileBytes(f: File) : Bytes {
    private val r = RandomAccessFile(f, "r")
    override val size = r.length()
    override fun read(off: Long, n: Int) = ByteArray(n).also { r.seek(off); r.readFully(it) }
    override fun close() = r.close()
}

/**
 * What a camera writes into a video besides picture and sound: phone model, lens, exposure, location, time
 * zone. ffmpeg leaves nearly all of it out of the small copy, so it is taken from the original and put back.
 *
 * MP4 and MOV files are nested boxes (4-byte size, 4-byte type, content). The info sits in `moov/udta`,
 * `moov/meta` and, on iPhones, `meta` inside the video track.
 */
class VideoInfo(
    private val udta: List<Box>, private val meta: ByteArray?, private val trackMeta: ByteArray?,
    /** The original says it is a QuickTime file (iPhones do); Gallery only reads Apple's entries in those. */
    private val quickTime: Boolean = false,
) {
    /** One box, header included. */
    class Box(val type: String, val raw: ByteArray)

    val isEmpty: Boolean get() = udta.isEmpty() && meta == null && trackMeta == null

    /**
     * Writes this info into [copy]. A new `moov` goes at the end of the file and the old one is then marked as
     * free space, so the picture and sound data never move and the file is valid at every step.
     * Returns false if there was nothing to add. Throws if [copy] isn't laid out as expected (it is left as it was).
     */
    fun putInto(copy: File): Boolean {
        if (isEmpty) return false
        val added = addInfo(copy)
        return (quickTime && markQuickTime(copy)) || added
    }

    /** Changes only the names in the file's first box, which is the same size either way. */
    private fun markQuickTime(copy: File): Boolean = RandomAccessFile(copy, "rw").use { f ->
        val head = ByteArray(8).also { f.readFully(it) }
        val n = u32(head, 0).toInt()
        if (type(head, 4) != "ftyp" || n !in 16..256 || n % 4 != 0) return false
        val old = ByteArray(n - 8).also { f.readFully(it) }
        val qt = "qt  ".toByteArray()
        // Brand, version 0, then the list of compatible brands.
        val new = qt + ByteArray(4) + ByteArray(n - 16) { qt[it % 4] }
        if (new.contentEquals(old)) return false
        f.seek(8)
        f.write(new)
        f.fd.sync()
        true
    }

    private fun addInfo(copy: File): Boolean {
        RandomAccessFile(copy, "rw").use { f ->
            val moov = FileBytes(copy).use { topBox(it, "moov") } ?: throw IllegalStateException("no moov box")
            val old = ByteArray(moov.second.toInt()).also { f.seek(moov.first); f.readFully(it) }
            val new = merge(old)
            if (new.contentEquals(old)) return false
            val end = f.length() // the old end, to go back to
            try {
                f.seek(end)
                f.write(new)
                f.fd.sync()
            } catch (e: Exception) {
                f.setLength(end) // no space, for example: as it was
                throw e
            }
            f.seek(moov.first + 4)
            f.write("free".toByteArray(Charsets.ISO_8859_1))
            f.fd.sync()
            // Read it back; anything unexpected and the file goes back to how it was.
            val ok = try {
                FileBytes(copy).use { b -> topBox(b, "moov")?.let { (at, n) -> b.read(at, n.toInt()).contentEquals(new) } ?: false }
            } catch (_: Exception) {
                false
            }
            if (!ok) {
                f.seek(moov.first + 4)
                f.write("moov".toByteArray(Charsets.ISO_8859_1))
                f.setLength(end)
                throw IllegalStateException("the info didn't read back")
            }
        }
        return true
    }

    private fun merge(moov: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var video = false
        var ownUdta = emptyList<Box>()
        for (b in children(moov, 8)) when (b.type) {
            "udta" -> ownUdta = children(b.raw, 8)
            "meta" -> if (meta == null) out.write(b.raw)
            "trak" -> if (trackMeta != null && !video && isVideo(b.raw)) {
                video = true
                val kids = children(b.raw, 8).filter { it.type != "meta" }.map { it.raw } + trackMeta
                out.write(box("trak", kids))
            } else out.write(b.raw)
            else -> out.write(b.raw)
        }
        // The camera's entries win; the copy's own (such as a second form of the location) stay.
        val have = udta.map { it.type }.toSet()
        val all = udta.map { it.raw } + ownUdta.filter { it.type !in have }.map { it.raw }
        if (all.isNotEmpty()) out.write(box("udta", all))
        if (meta != null) out.write(meta)
        return box("moov", listOf(out.toByteArray()))
    }

    companion object {
        private const val MAX_MOOV = 64L * 1024 * 1024

        /** The info in [src], or null if it isn't an MP4/MOV file. */
        fun of(src: Bytes): VideoInfo? {
            val (off, size) = topBox(src, "moov") ?: return null
            val moov = src.read(off, size.toInt())
            val kids = children(moov, 8)
            val track = kids.firstOrNull { it.type == "trak" && isVideo(it.raw) }
            val meta = kids.firstOrNull { it.type == "meta" }?.raw
            var udta = kids.filter { it.type == "udta" }.flatMap { children(it.raw, 8) }
            // Android phones name themselves in "auth", which is what Gallery shows. iPhones and others only use
            // their own entry, so their model is written there as well.
            if (udta.none { it.type == "auth" }) (meta?.let(::model) ?: quickTimeModel(udta))?.let { udta = listOf(auth(it)) + udta }
            return VideoInfo(
                udta,
                meta,
                track?.let { t -> children(t.raw, 8).firstOrNull { it.type == "meta" }?.raw },
                src.size >= 12 && src.read(4, 8).let { type(it, 0) == "ftyp" && type(it, 4) == "qt  " },
            )
        }

        /** "iPhone 18 Pro" from a `moov/meta` box (a list of names, then values by position). */
        private fun model(meta: ByteArray): String? = try {
            val start = if (meta.size >= 16 && type(meta, 12) == "hdlr") 8 else 12 // QuickTime or MP4 form
            val parts = children(meta, start)
            val keys = parts.first { it.type == "keys" }.raw
            val names = ArrayList<String>()
            var i = 16
            while (i + 8 <= keys.size) {
                val n = u32(keys, i).toInt()
                if (n < 8 || i + n > keys.size) break
                names += String(keys, i + 8, n - 8, Charsets.UTF_8)
                i += n
            }
            val at = names.indexOfFirst { it == "com.apple.quicktime.model" || it == "com.android.model" } + 1
            children(parts.first { it.type == "ilst" }.raw, 8).firstOrNull { at > 0 && u32(it.raw, 4) == at.toLong() }
                ?.let { item -> children(item.raw, 8).first { it.type == "data" }.raw }
                ?.let { d -> String(d, 16, d.size - 16, Charsets.UTF_8).trim('\u0000', ' ').ifEmpty { null } }
        } catch (_: Exception) {
            null
        }

        /** The model in the older QuickTime form used by many cameras: `udta/©mod`, length, language, text. */
        private fun quickTimeModel(udta: List<Box>): String? = udta.firstOrNull { it.type == "\u00a9mod" && it.raw.size > 12 }?.raw?.let { b ->
            val n = ((b[8].toInt() and 255) shl 8) or (b[9].toInt() and 255)
            String(b, 12, minOf(n, b.size - 12), Charsets.UTF_8).trim('\u0000', ' ').ifEmpty { null }
        }

        /** Same layout as a Samsung phone's: version and flags, language "eng", text, end. */
        private fun auth(name: String) = Box("auth", box("auth", listOf(byteArrayOf(0, 0, 0, 0, 0x15, 0xC7.toByte()), name.toByteArray(), byteArrayOf(0))))

        private fun u32(b: ByteArray, i: Int): Long =
            ((b[i].toLong() and 255) shl 24) or ((b[i + 1].toLong() and 255) shl 16) or ((b[i + 2].toLong() and 255) shl 8) or (b[i + 3].toLong() and 255)

        private fun type(b: ByteArray, i: Int) = String(b, i, 4, Charsets.ISO_8859_1)

        /** Offset and size of the first top-level box of this type. */
        private fun topBox(s: Bytes, want: String): Pair<Long, Long>? {
            var at = 0L
            while (at + 8 <= s.size) {
                val h = s.read(at, 8)
                var size = u32(h, 0)
                val t = type(h, 4)
                if (size == 1L) {
                    if (at + 16 > s.size) return null
                    val l = s.read(at + 8, 8)
                    size = (u32(l, 0) shl 32) or u32(l, 4)
                } else if (size == 0L) size = s.size - at
                if (size < 8 || size > s.size - at) return null
                if (t == want) return if (size <= MAX_MOOV && u32(h, 0) > 1) at to size else null
                at += size
            }
            return null
        }

        /** The boxes inside a box, starting [from] bytes in. Stops at anything malformed (some cameras end with zeros). */
        fun children(b: ByteArray, from: Int): List<Box> {
            val out = ArrayList<Box>()
            var i = from
            while (i + 8 <= b.size) {
                val n = u32(b, i)
                if (n < 8 || n > b.size - i) break
                out += Box(type(b, i + 4), b.copyOfRange(i, i + n.toInt()))
                i += n.toInt()
            }
            return out
        }

        private fun isVideo(trak: ByteArray): Boolean {
            val mdia = children(trak, 8).firstOrNull { it.type == "mdia" } ?: return false
            val hdlr = children(mdia.raw, 8).firstOrNull { it.type == "hdlr" }?.raw ?: return false
            return hdlr.size >= 20 && type(hdlr, 16) == "vide"
        }

        fun box(type: String, parts: List<ByteArray>): ByteArray {
            val n = 8 + parts.sumOf { it.size }
            val out = ByteArrayOutputStream(n)
            out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            parts.forEach { out.write(it) }
            return out.toByteArray()
        }
    }
}
