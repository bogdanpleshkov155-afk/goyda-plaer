package com.goyda.player

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Список благодарностей. Источник: подписанный JSON из репозитория (если задан публичный ключ),
 * иначе — встроенный в APK файл. Подпись ECDSA P-256 (SHA256withECDSA), приватный ключ только в GitHub Secrets.
 * Версия списка (sequence) не понижается: старый подписанный файл не применяется.
 */
internal object CreditsStore {
    /** Публичный ключ в DER/Base64. Пусто — удалённые обновления отключены, показывается встроенный список. */
    const val PUBLIC_KEY_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAErv6vaf3ci4GKkdYXR1fqGrWKNncUvZcB5CYyIq6pv66z2PjL2cfM95tiKKNGwfYMfLwo6Jm7/ifkajWxGmvoLw=="
    // Keep remote URLs aligned with the actual app/src/main/assets location in the repository.
    const val REMOTE_JSON = "https://raw.githubusercontent.com/bogdanpleshkov155-afk/goyda-plaer/main/app/src/main/assets/credits.json"
    const val REMOTE_SIG = "https://raw.githubusercontent.com/bogdanpleshkov155-afk/goyda-plaer/main/app/src/main/assets/credits.json.sig"
    private const val MAX_BYTES = 512 * 1024
    private const val CACHE_JSON = "credits_cache.json"
    private const val CACHE_SIG = "credits_cache.sig"

    class Loaded(val doc: JSONObject, val sequence: Int, val source: String)

    fun load(context: Context): Loaded {
        val cacheJson = File(context.filesDir, CACHE_JSON)
        val cacheSig = File(context.filesDir, CACHE_SIG)
        val cached = try {
            if (cacheJson.isFile && cacheSig.isFile && cacheJson.length() <= MAX_BYTES) {
                val bytes = cacheJson.readBytes()
                if (verify(bytes, cacheSig.readText())) parse(bytes, "сохранено на устройстве") else null
            } else null
        } catch (_: Exception) { null }

        if (PUBLIC_KEY_B64.isNotBlank()) {
            try {
                val bytes = fetch(REMOTE_JSON)
                val sig = String(fetch(REMOTE_SIG), Charsets.UTF_8)
                if (verify(bytes, sig)) {
                    val remote = parse(bytes, "с сервера, подпись проверена")
                    if (cached == null || remote.sequence >= cached.sequence) {
                        // Сначала пишем временные файлы, затем атомарно заменяем кэш.
                        val jsonTmp = File(context.filesDir, "$CACHE_JSON.tmp")
                        val sigTmp = File(context.filesDir, "$CACHE_SIG.tmp")
                        jsonTmp.writeBytes(bytes)
                        sigTmp.writeText(sig)
                        if (!jsonTmp.renameTo(cacheJson)) {
                            cacheJson.delete()
                            if (!jsonTmp.renameTo(cacheJson)) throw IllegalStateException("Не удалось сохранить кэш JSON")
                        }
                        if (!sigTmp.renameTo(cacheSig)) {
                            cacheSig.delete()
                            if (!sigTmp.renameTo(cacheSig)) throw IllegalStateException("Не удалось сохранить кэш подписи")
                        }
                        return remote
                    }
                }
            } catch (_: Exception) { }
        }
        if (cached != null) return cached
        val bundled = context.assets.open("credits.json").use { it.readBytes() }
        return parse(bundled, "встроенный список приложения")
    }

    fun verify(data: ByteArray, signatureB64: String): Boolean {
        if (PUBLIC_KEY_B64.isBlank()) return false
        return try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT)))
            val v = Signature.getInstance("SHA256withECDSA")
            v.initVerify(key)
            v.update(data)
            v.verify(Base64.decode(signatureB64.trim(), Base64.DEFAULT))
        } catch (_: Exception) { false }
    }

    private fun parse(bytes: ByteArray, source: String): Loaded {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "Некорректный размер списка" }
        val doc = JSONObject(String(bytes, Charsets.UTF_8))
        require(doc.optInt("sequence", -1) >= 0) { "Не задана версия списка" }
        require(doc.optJSONArray("categories") != null) { "Не найден список категорий" }
        return Loaded(doc, doc.optInt("sequence"), source)
    }

    private fun fetch(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            require(conn.url.protocol == "https" && conn.url.host == "raw.githubusercontent.com") { "Недоверенный адрес источника" }
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IllegalStateException("Файл слишком большой")
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }
}
