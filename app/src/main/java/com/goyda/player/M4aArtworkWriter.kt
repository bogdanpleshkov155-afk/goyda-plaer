package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Встраивает обложку в M4A/MP4 (атом moov/udta/meta/ilst/covr).
 * Остальные теги сохраняются, прежняя обложка заменяется (дубликаты не накапливаются).
 * Если moov стоит перед mdat, смещения чанков (stco/co64) пересчитываются.
 * Фрагментированный MP4 (moof) не поддерживается — возвращается false, файл не трогается.
 */
internal object M4aArtworkWriter {
    private const val MAX_MOOV = 64L * 1024L * 1024L
    private val CONTAINERS = setOf("trak", "mdia", "minf", "stbl")

    private class Atom(val type: String, val start: Int, val end: Int)

    fun write(resolver: ContentResolver, uri: Uri, cover: ByteArray): Boolean {
        if (cover.isEmpty() || cover.size > ArtworkFileIo.MAX_COVER) return false
        val covr = box("covr", box("data", ArtworkFileIo.int32be(if (ArtworkFileIo.isPng(cover)) 14 else 13), ArtworkFileIo.int32be(0), cover))
        return rewriteFile(resolver, uri) { ilst -> replaceCovr(ilst, covr) }
    }

    /** Записывает теги в атомы ©nam, ©ART, ©alb, ©day; обложка и остальные теги сохраняются. */
    fun updateTags(resolver: ContentResolver, uri: Uri, edit: TagEdit): Boolean =
        rewriteFile(resolver, uri) { ilst -> applyTags(ilst, edit) }

    private fun rewriteFile(resolver: ContentResolver, uri: Uri, ilstEdit: (ByteArray) -> ByteArray): Boolean {
        var source: File? = null
        var patched: File? = null
        try {
            val src = ArtworkFileIo.stage(resolver, uri, ".m4a") ?: return false
            source = src
            val outFile = File.createTempFile("goyda-m4a-patched-", ".m4a")
            patched = outFile
            var moovPos = -1L
            var moovSize = 0L
            var moovPayload = ByteArray(0)
            RandomAccessFile(src, "r").use { raf ->
                val length = raf.length()
                var pos = 0L
                var first = true
                while (pos + 8 <= length) {
                    raf.seek(pos)
                    val header = ByteArray(8)
                    raf.readFully(header)
                    var size = u32(header, 0)
                    val type = String(header, 4, 4, Charsets.ISO_8859_1)
                    if (first && type != "ftyp") return false
                    first = false
                    val headerSize32 = size
                    if (size == 1L) {
                        val ext = ByteArray(8)
                        raf.readFully(ext)
                        size = u64(ext, 0)
                    } else if (size == 0L) size = length - pos
                    if (size < 8 || pos + size > length) return false
                    if (type == "moof") return false
                    if (type == "moov") {
                        if (moovPos >= 0 || headerSize32 == 1L || size > MAX_MOOV) return false
                        moovPos = pos
                        moovSize = size
                    }
                    pos += size
                }
                if (moovPos < 0) return false
                raf.seek(moovPos + 8)
                moovPayload = ByteArray((moovSize - 8).toInt())
                raf.readFully(moovPayload)
            }

            val newMoov = box("moov", rewriteMoov(moovPayload, ilstEdit))
            val delta = newMoov.size.toLong() - moovSize
            if (delta != 0L) patchOffsets(newMoov, 8, newMoov.size, moovPos + moovSize, delta)

            FileOutputStream(outFile).use { out ->
                copyRange(src, 0, moovPos, out)
                out.write(newMoov)
                copyRange(src, moovPos + moovSize, src.length() - (moovPos + moovSize), out)
                out.fd.sync()
            }
            if (outFile.length() != src.length() + delta) return false
            return ArtworkFileIo.commit(resolver, uri, outFile, src)
        } catch (_: Exception) {
            return false
        } finally {
            source?.delete()
            patched?.delete()
        }
    }

    private fun rewriteMoov(payload: ByteArray, edit: (ByteArray) -> ByteArray): ByteArray {
        val udta = atoms(payload, 0, payload.size).firstOrNull { it.type == "udta" }
        val out = ByteArrayOutputStream()
        if (udta == null) {
            out.write(payload)
            out.write(box("udta", newMeta(edit)))
        } else {
            out.write(payload, 0, udta.start)
            out.write(box("udta", rewriteUdta(payload.copyOfRange(udta.start + 8, udta.end), edit)))
            out.write(payload, udta.end, payload.size - udta.end)
        }
        return out.toByteArray()
    }

    private fun rewriteUdta(payload: ByteArray, edit: (ByteArray) -> ByteArray): ByteArray {
        val meta = atoms(payload, 0, payload.size).firstOrNull { it.type == "meta" }
        val out = ByteArrayOutputStream()
        if (meta == null) {
            out.write(payload)
            out.write(newMeta(edit))
        } else {
            out.write(payload, 0, meta.start)
            out.write(box("meta", rewriteMeta(payload.copyOfRange(meta.start + 8, meta.end), edit)))
            out.write(payload, meta.end, payload.size - meta.end)
        }
        return out.toByteArray()
    }

    private fun rewriteMeta(meta: ByteArray, edit: (ByteArray) -> ByteArray): ByteArray {
        val offset = when {
            meta.size >= 12 && typeAt(meta, 8) == "hdlr" -> 4 // полноценный box: version/flags + атомы
            meta.size >= 8 && typeAt(meta, 4) == "hdlr" -> 0 // QuickTime-вариант без version/flags
            else -> 4
        }
        val kids = atoms(meta, offset, meta.size)
        val hdlr = kids.firstOrNull { it.type == "hdlr" }
        if (hdlr != null && hdlr.end - hdlr.start >= 20 && String(meta, hdlr.start + 16, 4, Charsets.ISO_8859_1) != "mdir") {
            throw IllegalStateException("Нестандартный набор тегов MP4 — встраивание не поддерживается")
        }
        val ilst = kids.firstOrNull { it.type == "ilst" }
        val out = ByteArrayOutputStream()
        out.write(meta, 0, offset)
        if (ilst == null) {
            out.write(meta, offset, meta.size - offset)
            out.write(box("ilst", edit(ByteArray(0))))
        } else {
            out.write(meta, offset, ilst.start - offset)
            out.write(box("ilst", edit(meta.copyOfRange(ilst.start + 8, ilst.end))))
            out.write(meta, ilst.end, meta.size - ilst.end)
        }
        return out.toByteArray()
    }

    /** Убирает все прежние covr и добавляет одну новую обложку. */
    private fun replaceCovr(payload: ByteArray, covr: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        atoms(payload, 0, payload.size).filter { it.type != "covr" }.forEach { out.write(payload, it.start, it.end - it.start) }
        out.write(covr)
        return out.toByteArray()
    }

    /** Заменяет текстовые атомы тегов; остальные атомы (в том числе covr) остаются без изменений. */
    private fun applyTags(payload: ByteArray, edit: TagEdit): ByteArray {
        val changes = LinkedHashMap<String, String>()
        edit.title?.let { changes["\u00A9nam"] = it }
        edit.artist?.let { changes["\u00A9ART"] = it }
        edit.album?.let { changes["\u00A9alb"] = it }
        edit.year?.let { changes["\u00A9day"] = if (it > 0) it.toString() else "" }
        val out = ByteArrayOutputStream()
        atoms(payload, 0, payload.size).filter { it.type !in changes.keys }.forEach { out.write(payload, it.start, it.end - it.start) }
        for ((type, value) in changes) {
            if (value.isEmpty()) continue
            out.write(box(type, box("data", ArtworkFileIo.int32be(1), ArtworkFileIo.int32be(0), value.toByteArray(Charsets.UTF_8))))
        }
        return out.toByteArray()
    }

    private fun newMeta(edit: (ByteArray) -> ByteArray): ByteArray =
        box("meta", ByteArray(4), hdlrMdir(), box("ilst", edit(ByteArray(0))))

    private fun hdlrMdir(): ByteArray =
        box("hdlr", ByteArray(8), "mdir".toByteArray(Charsets.ISO_8859_1), "appl".toByteArray(Charsets.ISO_8859_1), ByteArray(8), ByteArray(1))

    private fun patchOffsets(buf: ByteArray, from: Int, to: Int, boundary: Long, delta: Long) {
        for (a in atoms(buf, from, to)) {
            when {
                a.type in CONTAINERS -> patchOffsets(buf, a.start + 8, a.end, boundary, delta)
                a.type == "stco" -> {
                    val count = u32(buf, a.start + 12).toInt()
                    var p = a.start + 16
                    if (count < 0 || p + count.toLong() * 4 > a.end) throw IllegalStateException("Повреждённый stco")
                    repeat(count) {
                        val v = u32(buf, p)
                        if (v >= boundary) {
                            val nv = v + delta
                            if (nv < 0 || nv > 0xFFFFFFFFL) throw IllegalStateException("Смещение stco вышло за 32 бита")
                            put32(buf, p, nv)
                        }
                        p += 4
                    }
                }
                a.type == "co64" -> {
                    val count = u32(buf, a.start + 12).toInt()
                    var p = a.start + 16
                    if (count < 0 || p + count.toLong() * 8 > a.end) throw IllegalStateException("Повреждённый co64")
                    repeat(count) {
                        val v = u64(buf, p)
                        if (v >= boundary) put64(buf, p, v + delta)
                        p += 8
                    }
                }
            }
        }
    }

    private fun atoms(buf: ByteArray, from: Int, to: Int): List<Atom> {
        val list = ArrayList<Atom>()
        var p = from
        while (p + 8 <= to) {
            val size = u32(buf, p)
            if (size < 8 || p + size > to) throw IllegalStateException("Повреждённая структура MP4")
            list.add(Atom(typeAt(buf, p + 4), p, (p + size).toInt()))
            p += size.toInt()
        }
        return list
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val size = 8 + parts.sumOf { it.size }
        val out = ByteArrayOutputStream(size)
        out.write(ArtworkFileIo.int32be(size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun copyRange(file: File, start: Long, count: Long, out: OutputStream) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buffer = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw IllegalStateException("Неожиданный конец файла")
                out.write(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun typeAt(b: ByteArray, o: Int) = String(b, o, 4, Charsets.ISO_8859_1)
    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or ((b[o + 1].toLong() and 0xff) shl 16) or ((b[o + 2].toLong() and 0xff) shl 8) or (b[o + 3].toLong() and 0xff)
    private fun u64(b: ByteArray, o: Int): Long = (u32(b, o) shl 32) or u32(b, o + 4)
    private fun put32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
    private fun put64(b: ByteArray, o: Int, v: Long) { put32(b, o, v ushr 32); put32(b, o + 4, v and 0xFFFFFFFFL) }
}
