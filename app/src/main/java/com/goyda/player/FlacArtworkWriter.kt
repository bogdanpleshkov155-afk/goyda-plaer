package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Заменяет блок PICTURE во FLAC, не трогая аудиокадры и остальные метаданные.
 * Прежние обложки удаляются, поэтому повторная замена не создаёт дубликатов.
 */
internal object FlacArtworkWriter {
    private const val MAX_METADATA = 32 * 1024 * 1024

    fun write(resolver: ContentResolver, uri: Uri, cover: ByteArray, mimeType: String = "image/jpeg"): Boolean {
        if (cover.isEmpty() || cover.size > ArtworkFileIo.MAX_COVER) return false
        return update(resolver, uri) { blocks ->
            blocks.removeAll { it.first == 6 }
            blocks.add(6 to pictureBlock(cover, mimeType))
            true
        }
    }

    /** Записывает теги в блок VORBIS_COMMENT (тип 4); остальные блоки и аудио не меняются. */
    fun updateTags(resolver: ContentResolver, uri: Uri, edit: TagEdit): Boolean =
        update(resolver, uri) { blocks ->
            val index = blocks.indexOfFirst { it.first == 4 }
            val parsed = if (index >= 0) TagFileWriter.parseVorbisBlock(blocks[index].second) else null
            if (index >= 0 && parsed == null) {
                false
            } else {
                val vendor = parsed?.first ?: "Goyda Player".toByteArray(Charsets.UTF_8)
                val comments = TagFileWriter.applyVorbis(parsed?.second ?: emptyList(), edit)
                val block = 4 to TagFileWriter.buildVorbisBlock(vendor, comments)
                if (index >= 0) blocks[index] = block else blocks.add(block)
                true
            }
        }

    private fun update(resolver: ContentResolver, uri: Uri, editor: (MutableList<Pair<Int, ByteArray>>) -> Boolean): Boolean {
        var source: File? = null
        var patched: File? = null
        try {
            val src = ArtworkFileIo.stage(resolver, uri, ".flac") ?: return false
            source = src
            val out = File.createTempFile("goyda-flac-patched-", ".flac")
            patched = out
            if (!buildPatched(src, out, editor)) return false
            return ArtworkFileIo.commit(resolver, uri, out, src)
        } catch (_: Exception) {
            return false
        } finally {
            source?.delete()
            patched?.delete()
        }
    }

    private fun buildPatched(source: File, patched: File, editor: (MutableList<Pair<Int, ByteArray>>) -> Boolean): Boolean {
        FileInputStream(source).use { input ->
            val magic = ByteArray(4)
            readFully(input, magic)
            if (!magic.contentEquals("fLaC".toByteArray(Charsets.US_ASCII))) return false
            val blocks = ArrayList<Pair<Int, ByteArray>>()
            var metadataBytes = 0
            var last = false
            while (!last) {
                val h = ByteArray(4)
                readFully(input, h)
                last = (h[0].toInt() and 0x80) != 0
                val type = h[0].toInt() and 0x7f
                val length = ((h[1].toInt() and 0xff) shl 16) or ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
                metadataBytes += length
                if (metadataBytes > MAX_METADATA) return false
                val data = ByteArray(length)
                readFully(input, data)
                blocks.add(type to data)
            }
            if (!editor(blocks)) return false
            FileOutputStream(patched).use { output ->
                output.write("fLaC".toByteArray(Charsets.US_ASCII))
                blocks.forEachIndexed { index, block ->
                    val type = block.first
                    val data = block.second
                    require(data.size <= 0xFFFFFF) { "Блок метаданных слишком большой" }
                    output.write(type or (if (index == blocks.lastIndex) 0x80 else 0))
                    output.write((data.size ushr 16) and 0xff)
                    output.write((data.size ushr 8) and 0xff)
                    output.write(data.size and 0xff)
                    output.write(data)
                }
                copyRest(input, output)
                output.fd.sync()
            }
        }
        return true
    }

    private fun pictureBlock(image: ByteArray, mimeType: String): ByteArray {
        val mime = (if (mimeType.startsWith("image/")) mimeType else "image/jpeg").toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(ArtworkFileIo.int32be(3)) // front cover
            write(ArtworkFileIo.int32be(mime.size)); write(mime)
            write(ArtworkFileIo.int32be(0)) // пустое описание
            write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0)); write(ArtworkFileIo.int32be(0))
            write(ArtworkFileIo.int32be(image.size)); write(image)
        }.toByteArray()
    }

    private fun readFully(input: InputStream, data: ByteArray) {
        var at = 0
        while (at < data.size) {
            val n = input.read(data, at, data.size - at)
            if (n < 0) throw IllegalArgumentException("Обрезанные метаданные FLAC")
            at += n
        }
    }

    private fun copyRest(input: InputStream, output: OutputStream) {
        ArtworkFileIo.copyBounded(input, output, ArtworkFileIo.MAX_FILE)
    }
}
