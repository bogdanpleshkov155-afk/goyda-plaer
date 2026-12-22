package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Встраивает обложку в Ogg Vorbis и Ogg Opus как Vorbis-комментарий METADATA_BLOCK_PICTURE.
 * Старые METADATA_BLOCK_PICTURE удаляются (дубликаты не накапливаются), остальные теги сохраняются.
 * Страницы заголовков пересобираются, у остальных страниц пересчитываются номера и контрольная сумма CRC.
 * Ogg FLAC и цепочечные (chained) потоки не поддерживаются — возвращается false, файл не трогается.
 */
internal object OggArtworkWriter {
    private const val PICTURE_KEY = "METADATA_BLOCK_PICTURE="
    private val CRC_TABLE = IntArray(256).also { table ->
        for (i in 0 until 256) {
            var r = i shl 24
            repeat(8) { r = if (r and Int.MIN_VALUE != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
            table[i] = r
        }
    }

    private class Page(val header: ByteArray, val body: ByteArray) {
        val flags: Int get() = header[5].toInt() and 0xff
        val serial: Int get() = le32(header, 14)
        val seq: Int get() = le32(header, 18)
        val segmentCount: Int get() = header[26].toInt() and 0xff
        fun segment(i: Int): Int = header[27 + i].toInt() and 0xff
    }

    fun write(resolver: ContentResolver, uri: Uri, cover: ByteArray): Boolean {
        if (cover.isEmpty() || cover.size > ArtworkFileIo.MAX_COVER) return false
        val picture = (PICTURE_KEY + Base64.encodeToString(pictureBlock(cover), Base64.NO_WRAP)).toByteArray(Charsets.UTF_8)
        return update(resolver, uri) { comments -> comments.filter { !isPictureComment(it) } + picture }
    }

    /** Записывает теги в Vorbis-комментарии (Ogg Vorbis и Opus); остальные комментарии сохраняются. */
    fun updateTags(resolver: ContentResolver, uri: Uri, edit: TagEdit): Boolean =
        update(resolver, uri) { comments -> TagFileWriter.applyVorbis(comments, edit) }

    private fun isPictureComment(item: ByteArray): Boolean =
        item.size >= PICTURE_KEY.length && String(item, 0, PICTURE_KEY.length, Charsets.UTF_8).equals(PICTURE_KEY, ignoreCase = true)

    private fun update(resolver: ContentResolver, uri: Uri, editor: (List<ByteArray>) -> List<ByteArray>): Boolean {
        var source: File? = null
        var patched: File? = null
        try {
            val src = ArtworkFileIo.stage(resolver, uri, ".ogg") ?: return false
            source = src
            val outFile = File.createTempFile("goyda-ogg-patched-", ".ogg")
            patched = outFile
            var ok = false
            DataInputStream(BufferedInputStream(FileInputStream(src), 1 shl 18)).use { input ->
                FileOutputStream(outFile).use { raw ->
                    val out = BufferedOutputStream(raw, 1 shl 18)
                    ok = rewrite(input, out, editor)
                    out.flush()
                    raw.fd.sync()
                }
            }
            if (!ok) return false
            return ArtworkFileIo.commit(resolver, uri, outFile, src)
        } catch (_: Exception) {
            return false
        } finally {
            source?.delete()
            patched?.delete()
        }
    }

    private fun rewrite(input: DataInputStream, out: OutputStream, editor: (List<ByteArray>) -> List<ByteArray>): Boolean {
        val first = readPage(input) ?: return false
        if (first.flags and 0x02 == 0 || first.segmentCount == 0 || first.segment(first.segmentCount - 1) == 255) return false
        val isOpus: Boolean
        val headerPackets: Int
        when {
            startsWith(first.body, byteArrayOf(0x01) + "vorbis".toByteArray(Charsets.US_ASCII)) -> { isOpus = false; headerPackets = 3 }
            startsWith(first.body, "OpusHead".toByteArray(Charsets.US_ASCII)) -> { isOpus = true; headerPackets = 2 }
            else -> return false
        }
        val serial = first.serial
        val packets = ArrayList<ByteArray>()
        val current = ByteArrayOutputStream()
        var oldPages = 0
        while (packets.size < headerPackets - 1) {
            val page = readPage(input) ?: return false
            if (page.serial != serial) return false
            oldPages++
            var offset = 0
            for (i in 0 until page.segmentCount) {
                val len = page.segment(i)
                current.write(page.body, offset, len)
                offset += len
                if (len < 255) {
                    packets.add(current.toByteArray())
                    current.reset()
                }
            }
        }
        // Заголовки должны заканчиваться ровно на границе страницы, иначе структура нестандартная.
        if (packets.size != headerPackets - 1 || current.size() != 0) return false

        packets[0] = rebuildComments(packets[0], isOpus, editor) ?: return false

        out.write(first.header)
        out.write(first.body)
        val newPages = paginate(packets, serial, out)
        val delta = newPages - oldPages
        while (true) {
            val page = readPage(input) ?: break
            if (page.serial != serial) return false
            if (delta != 0) {
                putLe32(page.header, 18, page.seq + delta)
                putLe32(page.header, 22, 0)
                putLe32(page.header, 22, crc(page.header, page.body))
            }
            out.write(page.header)
            out.write(page.body)
        }
        return true
    }

    private fun rebuildComments(packet: ByteArray, isOpus: Boolean, editor: (List<ByteArray>) -> List<ByteArray>): ByteArray? {
        val prefix = if (isOpus) "OpusTags".toByteArray(Charsets.US_ASCII) else byteArrayOf(0x03) + "vorbis".toByteArray(Charsets.US_ASCII)
        if (!startsWith(packet, prefix)) return null
        var p = prefix.size
        val vendorLength = le32(packet, p); p += 4
        if (vendorLength < 0 || p + vendorLength > packet.size) return null
        val vendor = packet.copyOfRange(p, p + vendorLength); p += vendorLength
        val count = le32(packet, p); p += 4
        if (count < 0) return null
        val parsed = ArrayList<ByteArray>()
        for (i in 0 until count) {
            val len = le32(packet, p); p += 4
            if (len < 0 || p + len > packet.size) return null
            parsed.add(packet.copyOfRange(p, p + len)); p += len
        }
        val comments = editor(parsed)
        val out = ByteArrayOutputStream()
        out.write(prefix)
        out.write(le32bytes(vendor.size)); out.write(vendor)
        out.write(le32bytes(comments.size))
        comments.forEach { out.write(le32bytes(it.size)); out.write(it) }
        if (!isOpus) out.write(0x01) // framing bit Vorbis
        return out.toByteArray()
    }

    private fun pictureBlock(image: ByteArray): ByteArray {
        val mime = (if (ArtworkFileIo.isPng(image)) "image/png" else "image/jpeg").toByteArray(Charsets.US_ASCII)
        return ByteArrayOutputStream().apply {
            write(ArtworkFileIo.int32be(3)) // front cover
            write(ArtworkFileIo.int32be(mime.size)); write(mime)
            write(ArtworkFileIo.int32be(0)) // пустое описание
            write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0))
            write(ArtworkFileIo.int32be(image.size)); write(image)
        }.toByteArray()
    }

    /** Упаковывает пакеты заголовков в страницы с номерами с 1. Возвращает число записанных страниц. */
    private fun paginate(packets: List<ByteArray>, serial: Int, out: OutputStream): Int {
        val all = ByteArrayOutputStream()
        val segments = ArrayList<Int>()
        for (packet in packets) {
            all.write(packet)
            repeat(packet.size / 255) { segments.add(255) }
            segments.add(packet.size % 255)
        }
        val data = all.toByteArray()
        var index = 0
        var bytePos = 0
        var seq = 1
        var continued = false
        while (index < segments.size) {
            val count = minOf(255, segments.size - index)
            var bodyLength = 0
            var completes = false
            for (k in 0 until count) {
                val len = segments[index + k]
                bodyLength += len
                if (len < 255) completes = true
            }
            val header = ByteArray(27 + count)
            header[0] = 'O'.code.toByte(); header[1] = 'g'.code.toByte(); header[2] = 'g'.code.toByte(); header[3] = 'S'.code.toByte()
            header[5] = (if (continued) 1 else 0).toByte()
            if (!completes) for (b in 6 until 14) header[b] = 0xFF.toByte() // granule = -1: ни один пакет не закончился
            putLe32(header, 14, serial)
            putLe32(header, 18, seq)
            header[26] = count.toByte()
            for (k in 0 until count) header[27 + k] = segments[index + k].toByte()
            val body = data.copyOfRange(bytePos, bytePos + bodyLength)
            putLe32(header, 22, crc(header, body))
            out.write(header)
            out.write(body)
            continued = segments[index + count - 1] == 255
            index += count
            bytePos += bodyLength
            seq++
        }
        return seq - 1
    }

    private fun readPage(input: DataInputStream): Page? {
        val firstByte = input.read()
        if (firstByte < 0) return null
        val fixed = ByteArray(27)
        fixed[0] = firstByte.toByte()
        input.readFully(fixed, 1, 26)
        if (fixed[0] != 'O'.code.toByte() || fixed[1] != 'g'.code.toByte() || fixed[2] != 'g'.code.toByte() || fixed[3] != 'S'.code.toByte()) {
            throw IllegalStateException("Это не Ogg-поток или файл повреждён")
        }
        val count = fixed[26].toInt() and 0xff
        val table = ByteArray(count)
        input.readFully(table)
        var bodyLength = 0
        for (b in table) bodyLength += b.toInt() and 0xff
        val body = ByteArray(bodyLength)
        input.readFully(body)
        return Page(fixed + table, body)
    }

    private fun crc(header: ByteArray, body: ByteArray): Int {
        var c = 0
        for (b in header) c = (c shl 8) xor CRC_TABLE[((c ushr 24) xor (b.toInt() and 0xff)) and 0xff]
        for (b in body) c = (c shl 8) xor CRC_TABLE[((c ushr 24) xor (b.toInt() and 0xff)) and 0xff]
        return c
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    private fun le32bytes(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
    private fun putLe32(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v ushr 8).toByte(); b[o + 2] = (v ushr 16).toByte(); b[o + 3] = (v ushr 24).toByte() }
}
