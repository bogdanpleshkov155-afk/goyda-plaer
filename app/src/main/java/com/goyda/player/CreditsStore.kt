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

/** Signed public credits list with a copyable explanation when remote loading fails. */
internal object CreditsStore {
    const val PUBLIC_KEY_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEKBQdMO/fI8wj85uXQ7G+DwGcMR8vQ2YvWRnriI2zlxq2RfYG1fZ70PL6UP3SWaKET7Xcv+gE83j3V0Ia2Zfskw=="
    const val REMOTE_JSON = "https://raw.githubusercontent.com/bogdanpleshkov155-afk/goyda-plaer/main/app/src/main/assets/credits.json"
    const val REMOTE_SIG = "https://raw.githubusercontent.com/bogdanpleshkov155-afk/goyda-plaer/main/app/src/main/assets/credits.json.sig"
    private const val MAX_BYTES = 512 * 1024
    private const val CACHE_JSON = "credits_cache.json"
    private const val CACHE_SIG = "credits_cache.sig"

    class Loaded(val doc: JSONObject, val sequence: Int, val source: String, val diagnostic: String? = null)

    fun load(context: Context): Loaded {
        val cacheJson = File(context.filesDir, CACHE_JSON)
        val cacheSig = File(context.filesDir, CACHE_SIG)
        val cached = try {
            if (cacheJson.isFile && cacheSig.isFile && cacheJson.length() <= MAX_BYTES) {
                val bytes = cacheJson.readBytes()
                if (verify(bytes, cacheSig.readText())) parse(bytes, "сохранено на устройстве") else null
            } else null
        } catch (_: Exception) { null }

        var lastDiagnostic: String? = null
        if (PUBLIC_KEY_B64.isBlank()) {
            lastDiagnostic = "Ключ проверки подписи пустой."
        } else {
            for (attempt in 0 until 4) {
                var stage = "подключение к GitHub"
                try {
                    val cacheKey = "${System.currentTimeMillis()}_${attempt}_${System.nanoTime()}"
                    stage = "загрузка credits.json"
                    val bytes = fetch("$REMOTE_JSON?v=$cacheKey")
                    stage = "загрузка credits.json.sig"
                    val sig = String(fetch("$REMOTE_SIG?v=$cacheKey"), Charsets.UTF_8)
                    stage = "проверка цифровой подписи"
                    if (!verify(bytes, sig)) throw IllegalStateException("Подпись не совпадает с JSON")
                    stage = "проверка структуры JSON"
                    val remote = parse(bytes, "с сервера, подпись проверена")
                    if (cached == null || remote.sequence >= cached.sequence) {
                        stage = "сохранение проверенного списка"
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
                    return cached
                } catch (e: Exception) {
                    val message = e.message?.take(700) ?: "без описания"
                    lastDiagnostic = "Этап: $stage\nПопытка: ${attempt + 1} из 4\nТип: ${e.javaClass.simpleName}\nСообщение: $message"
                    if (attempt < 3) try { Thread.sleep(900L * (attempt + 1)) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }

        if (cached != null) {
            return Loaded(cached.doc, cached.sequence, cached.source, lastDiagnostic ?: "Удалённый список недоступен; использован проверенный кэш.")
        }

        val bundledBytes = context.assets.open("credits.json").use { it.readBytes() }
        val fallback = parse(bundledBytes, "встроенный список приложения (резервный режим)")
        return Loaded(
            fallback.doc,
            fallback.sequence,
            fallback.source,
            lastDiagnostic ?: "Удалённый список недоступен; использован встроенный список."
        )
    }

    fun verify(data: ByteArray, signatureB64: String): Boolean {
        if (PUBLIC_KEY_B64.isBlank()) return false
        return try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT)))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(data)
            verifier.verify(Base64.decode(signatureB64.trim(), Base64.DEFAULT))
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
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
            conn.setRequestProperty("Pragma", "no-cache")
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
