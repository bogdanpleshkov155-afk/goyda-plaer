package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream

/**
 * Изменение тегов. null — поле не трогать, пустая строка — удалить тег.
 * Для года: null — не менять, 0 — удалить, больше 0 — записать.
 */
internal data class TagEdit(val title: String?, val artist: String?, val album: String?, val year: Int?) {
    val isEmpty: Boolean get() = title == null && artist == null && album == null && year == null
}

/** Запись тегов прямо в аудиофайл (а не только в медиатеку Android). */
internal object TagFileWriter {
    /** Возвращает true, если теги записаны в файл. Для неподдерживаемых форматов возвращает false. */
    fun write(resolver: ContentResolver, uri: Uri, extension: String, edit: TagEdit): Boolean {
        if (edit.isEmpty) return true
        return try {
            when (extension.lowercase()) {
                "mp3" -> Mp3ArtworkWriter.writeTags(resolver, uri, edit)
                "flac" -> FlacArtworkWriter.updateTags(resolver, uri, edit)
                "m4a", "m4b", "mp4" -> M4aArtworkWriter.updateTags(resolver, uri, edit)
                "ogg", "oga", "opus" -> OggArtworkWriter.updateTags(resolver, uri, edit)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun startsWithKey(item: ByteArray, key: String): Boolean {
        val prefix = key.length + 1
        if (item.size < prefix || item[key.length] != '='.code.toByte()) return false
        for (i in key.indices) {
            val c = item[i].toInt().toChar().uppercaseChar()
            if (c != key[i].uppercaseChar()) return false
        }
        return true
    }

    /** Применяет изменения к списку Vorbis-комментариев (FLAC и Ogg). */
    fun applyVorbis(comments: List<ByteArray>, edit: TagEdit): List<ByteArray> {
        var list = comments
        fun replace(keys: List<String>, newKey: String, value: String?) {
            if (value == null) return
            list = list.filter { item -> keys.none { startsWithKey(item, it) } }
            if (value.isNotEmpty()) list = list + "$newKey=$value".toByteArray(Charsets.UTF_8)
        }
        replace(listOf("TITLE"), "TITLE", edit.title)
        replace(listOf("ARTIST"), "ARTIST", edit.artist)
        replace(listOf("ALBUM"), "ALBUM", edit.album)
        val year = edit.year
        if (year != null) replace(listOf("DATE", "YEAR"), "DATE", if (year > 0) year.toString() else "")
        return list
    }

    /** Разбор блока Vorbis comment: производитель и список комментариев. */
    fun parseVorbisBlock(block: ByteArray): Pair<ByteArray, List<ByteArray>>? {
        var p = 0
        fun readInt(): Int? {
            if (p + 4 > block.size) return null
            val v = (block[p].toInt() and 0xff) or ((block[p + 1].toInt() and 0xff) shl 8) or
                ((block[p + 2].toInt() and 0xff) shl 16) or ((block[p + 3].toInt() and 0xff) shl 24)
            p += 4
            return v
        }
        val vendorLength = readInt() ?: return null
        if (vendorLength < 0 || p + vendorLength > block.size) return null
        val vendor = block.copyOfRange(p, p + vendorLength)
        p += vendorLength
        val count = readInt() ?: return null
        if (count < 0) return null
        val items = ArrayList<ByteArray>()
        for (i in 0 until count) {
            val length = readInt() ?: return null
            if (length < 0 || p + length > block.size) return null
            items.add(block.copyOfRange(p, p + length))
            p += length
        }
        return vendor to items
    }

    fun buildVorbisBlock(vendor: ByteArray, comments: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(le32(vendor.size)); out.write(vendor)
        out.write(le32(comments.size))
        for (item in comments) { out.write(le32(item.size)); out.write(item) }
        return out.toByteArray()
    }

    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
}
