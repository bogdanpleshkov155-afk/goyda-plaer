package com.goyda.player

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Общие операции для писателей обложек: безопасная копия файла, откат при ошибке записи. */
internal object ArtworkFileIo {
    const val MAX_FILE = 1024L * 1024L * 1024L
    const val MAX_COVER = 8 * 1024 * 1024

    /** Копирует содержимое [uri] во временный файл. Возвращает null, если файл не открылся. */
    fun stage(resolver: ContentResolver, uri: Uri, suffix: String): File? {
        val file = File.createTempFile("goyda-art-", suffix)
        try {
            val input = resolver.openInputStream(uri)
            if (input == null) { file.delete(); return null }
            input.use { ins -> FileOutputStream(file).use { copyBounded(ins, it, MAX_FILE) } }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    /** Записывает [patched] поверх исходного файла; при сбое пытается вернуть [original]. */
    fun commit(resolver: ContentResolver, uri: Uri, patched: File, original: File): Boolean {
        try {
            val out = resolver.openOutputStream(uri, "wt") ?: return false
            out.use { o -> FileInputStream(patched).use { copyBounded(it, o, MAX_FILE * 2) } }
            return true
        } catch (_: Exception) {
            try {
                val out = resolver.openOutputStream(uri, "wt")
                out?.use { o -> FileInputStream(original).use { copyBounded(it, o, MAX_FILE * 2) } }
            } catch (_: Exception) { }
            return false
        }
    }

    fun copyBounded(input: InputStream, output: OutputStream, limit: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            require(total <= limit) { "Файл слишком большой" }
            output.write(buffer, 0, n)
        }
    }

    fun isPng(image: ByteArray): Boolean =
        image.size > 8 && image[0] == 0x89.toByte() && image[1] == 'P'.code.toByte() && image[2] == 'N'.code.toByte() && image[3] == 'G'.code.toByte()

    fun int32be(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
}
