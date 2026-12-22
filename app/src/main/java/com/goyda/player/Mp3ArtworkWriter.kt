package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Adds/replaces the front-cover APIC frame while retaining supported existing ID3 metadata. */
internal object Mp3ArtworkWriter {
    private const val MAX_AUDIO_FILE = 512L * 1024L * 1024L
    private const val MAX_COVER = 8 * 1024 * 1024
    private const val MAX_ID3_TAG = 32 * 1024 * 1024

    fun write(resolver: ContentResolver, uri: Uri, cover: ByteArray, mimeType: String = "image/jpeg"): Boolean {
        require(cover.isNotEmpty() && cover.size <= MAX_COVER) { "Размер обложки недопустим" }
        return rewrite(resolver, uri, { id -> id == "APIC" }) { major, frames -> buildTag(cover, mimeType, major, frames) }
    }

    /** Записывает название, исполнителя, альбом и год в ID3v2; остальные кадры (в том числе обложка) сохраняются. */
    fun writeTags(resolver: ContentResolver, uri: Uri, edit: TagEdit): Boolean {
        val dropIds = HashSet<String>()
        if (edit.title != null) dropIds.add("TIT2")
        if (edit.artist != null) dropIds.add("TPE1")
        if (edit.album != null) dropIds.add("TALB")
        if (edit.year != null) { dropIds.add("TYER"); dropIds.add("TDRC"); dropIds.add("TDAT") }
        return rewrite(resolver, uri, { id -> id in dropIds }) { major, old ->
            val frames = ArrayList<ByteArray>(old)
            val title = edit.title
            val artist = edit.artist
            val album = edit.album
            val year = edit.year
            if (!title.isNullOrEmpty()) frames.add(textFrame("TIT2", major, title, false))
            if (!artist.isNullOrEmpty()) frames.add(textFrame("TPE1", major, artist, false))
            if (!album.isNullOrEmpty()) frames.add(textFrame("TALB", major, album, false))
            if (year != null && year > 0) {
                if (major == 4) frames.add(textFrame("TDRC", major, year.toString(), false))
                else frames.add(textFrame("TYER", major, year.toString(), true))
            }
            assemble(major, frames)
        }
    }

    private fun rewrite(
        resolver: ContentResolver,
        uri: Uri,
        drop: (String) -> Boolean,
        build: (Int, List<ByteArray>) -> ByteArray
    ): Boolean {
        val source = File.createTempFile("goyda-source-", ".mp3")
        val patched = File.createTempFile("goyda-patched-", ".mp3")
        return try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(source).use { output -> copyBounded(input, output, MAX_AUDIO_FILE) }
            } ?: return false

            val (tagEnd, newTag) = readAndReplaceTag(source, drop, build) ?: return false
            FileInputStream(source).use { input ->
                skipFully(input, tagEnd)
                FileOutputStream(patched).use { output ->
                    output.write(newTag)
                    copyBounded(input, output, MAX_AUDIO_FILE)
                    output.fd.sync()
                }
            }
            try {
                resolver.openOutputStream(uri, "wt")?.use { output ->
                    FileInputStream(patched).use { input -> copyBounded(input, output, MAX_AUDIO_FILE + MAX_ID3_TAG) }
                } ?: return false
                true
            } catch (_: Exception) {
                // Best-effort rollback if a document provider fails after truncating the target.
                try {
                    resolver.openOutputStream(uri, "wt")?.use { output ->
                        FileInputStream(source).use { input -> copyBounded(input, output, MAX_AUDIO_FILE) }
                    }
                } catch (_: Exception) { }
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            source.delete()
            patched.delete()
        }
    }

    /** Returns the old tag length and a replacement tag. Unsupported tag encodings fail safely. */
    private fun readAndReplaceTag(file: File, drop: (String) -> Boolean, build: (Int, List<ByteArray>) -> ByteArray): Pair<Long, ByteArray>? {
        FileInputStream(file).use { input ->
            val header = ByteArray(10)
            var read = 0
            while (read < header.size) {
                val n = input.read(header, read, header.size - read)
                if (n < 0) break
                read += n
            }
            if (read < 10 || header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
                return 0L to build(3, emptyList())
            }
            val major = header[3].toInt() and 0xff
            val flags = header[5].toInt() and 0xff
            if (major !in 3..4) return null // v2.2 uses a different PIC frame format.
            if ((flags and 0x80) != 0) return null // Do not rewrite unsynchronised tags blindly.
            val bodySize = readSynchsafe(header, 6) ?: return null
            val footerSize = if (major == 4 && (flags and 0x10) != 0) 10 else 0
            val tagEnd = 10L + bodySize // ID3v2.4 tag size includes its optional footer.
            if (tagEnd > file.length() || bodySize > MAX_ID3_TAG || bodySize < footerSize) return null
            val body = ByteArray(bodySize)
            var offset = 0
            while (offset < body.size) {
                val n = input.read(body, offset, body.size - offset)
                if (n < 0) return null
                offset += n
            }
            if (footerSize > 0 && (body[body.size - 10] != '3'.code.toByte() || body[body.size - 9] != 'D'.code.toByte() || body[body.size - 8] != 'I'.code.toByte())) return null
            val frameBody = if (footerSize > 0) body.copyOf(body.size - footerSize) else body
            val frames = parseFrames(frameBody, major, flags, drop) ?: return null
            return tagEnd to build(major, frames)
        }
    }

    private fun parseFrames(body: ByteArray, major: Int, flags: Int, drop: (String) -> Boolean): List<ByteArray>? {
        var offset = 0
        if (major == 3 && (flags and 0x40) != 0) {
            if (body.size < 4) return null
            val extSize = readInt32(body, 0) ?: return null
            if (extSize < 6 || extSize > body.size - 4) return null
            offset = 4 + extSize
        } else if (major == 4 && (flags and 0x40) != 0) {
            if (body.size < 4) return null
            val extSize = readSynchsafe(body, 0) ?: return null
            if (extSize < 6 || extSize > body.size) return null
            offset = extSize
        }
        val kept = ArrayList<ByteArray>()
        while (offset < body.size) {
            if (body[offset] == 0.toByte()) break // padding
            if (body.size - offset < 10) return null
            val idBytes = body.copyOfRange(offset, offset + 4)
            val id = String(idBytes, Charsets.US_ASCII)
            if (!id.matches(Regex("[A-Z0-9]{4}"))) return null
            val size = if (major == 4) readSynchsafe(body, offset + 4) else readInt32(body, offset + 4)
            if (size == null || size < 0 || size > body.size - offset - 10) return null
            val end = offset + 10 + size
            if (!drop(id)) kept.add(body.copyOfRange(offset, end))
            offset = end
        }
        return kept
    }

    private fun buildTag(image: ByteArray, mime: String, major: Int, oldFrames: List<ByteArray>): ByteArray {
        val safeMime = if (mime.startsWith("image/")) mime else "image/jpeg"
        val payload = ByteArrayOutputStream().apply {
            write(safeMime.toByteArray(Charsets.ISO_8859_1)); write(0)
            write(3) // front cover
            write(0) // empty description
            write(image)
        }.toByteArray()
        val frame = ByteArrayOutputStream().apply {
            write("APIC".toByteArray(Charsets.US_ASCII))
            write(if (major == 4) synchsafe(payload.size) else int32(payload.size))
            write(byteArrayOf(0, 0))
            write(payload)
        }.toByteArray()
        val body = ByteArrayOutputStream().apply {
            oldFrames.forEach { write(it) }
            write(frame)
        }.toByteArray()
        require(body.size <= MAX_ID3_TAG)
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf(major.toByte(), 0, 0)) // strip obsolete extended-header/footer flags
            write(synchsafe(body.size))
            write(body)
        }.toByteArray()
    }

    private fun textFrame(id: String, major: Int, text: String, ascii: Boolean): ByteArray {
        val payload = ByteArrayOutputStream()
        if (major == 4) {
            payload.write(3) // UTF-8
            payload.write(text.toByteArray(Charsets.UTF_8))
        } else if (ascii) {
            payload.write(0) // ISO-8859-1
            payload.write(text.toByteArray(Charsets.ISO_8859_1))
        } else {
            payload.write(1) // UTF-16 с BOM
            payload.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
            payload.write(text.toByteArray(Charsets.UTF_16LE))
        }
        val data = payload.toByteArray()
        val frame = ByteArrayOutputStream()
        frame.write(id.toByteArray(Charsets.US_ASCII))
        frame.write(if (major == 4) synchsafe(data.size) else int32(data.size))
        frame.write(byteArrayOf(0, 0))
        frame.write(data)
        return frame.toByteArray()
    }

    private fun assemble(major: Int, frames: List<ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { body.write(it) }
        val bytes = body.toByteArray()
        require(bytes.size <= MAX_ID3_TAG)
        val tag = ByteArrayOutputStream()
        tag.write("ID3".toByteArray(Charsets.US_ASCII))
        tag.write(byteArrayOf(major.toByte(), 0, 0))
        tag.write(synchsafe(bytes.size))
        tag.write(bytes)
        return tag.toByteArray()
    }

    private fun readSynchsafe(bytes: ByteArray, offset: Int): Int? {
        if (offset < 0 || offset + 4 > bytes.size) return null
        for (i in 0..3) if ((bytes[offset + i].toInt() and 0x80) != 0) return null
        return ((bytes[offset].toInt() and 0x7f) shl 21) or ((bytes[offset + 1].toInt() and 0x7f) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7f) shl 7) or (bytes[offset + 3].toInt() and 0x7f)
    }

    private fun readInt32(bytes: ByteArray, offset: Int): Int? {
        if (offset < 0 || offset + 4 > bytes.size) return null
        val value = ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
        return value.takeIf { it >= 0 }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped
            else if (input.read() < 0) throw IllegalStateException("Некорректный ID3-тег") else remaining--
        }
    }

    private fun synchsafe(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7f).toByte(), ((value ushr 14) and 0x7f).toByte(),
        ((value ushr 7) and 0x7f).toByte(), (value and 0x7f).toByte()
    )

    private fun int32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
    )

    private fun copyBounded(input: InputStream, output: OutputStream, limit: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= limit) { "Аудиофайл слишком большой для безопасного обновления обложки" }
            output.write(buffer, 0, count)
        }
    }
}
