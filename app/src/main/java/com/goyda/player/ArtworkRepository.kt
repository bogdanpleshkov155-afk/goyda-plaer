package com.goyda.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.Normalizer

internal object ArtworkRepository {
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    private const val USER_AGENT = "GoydaPlayer/0.7.21 (https://github.com/bogdanpleshkov155-afk/goyda-plaer)"
    @Volatile private var lastMusicBrainzRequestAt = 0L

    fun findBytes(context: Context, artist: String, album: String): ByteArray? {
        if (artist.isBlank() || album.isBlank()) return null
        val key = hash("${normalize(artist)}|${normalize(album)}")
        val cached = File(File(context.cacheDir, "online_artwork"), "$key.jpg")
        // Populate the same cache used by the player artwork preview.
        // find() decodes a Bitmap; this byte-only caller must release it immediately.
        val decoded = find(context, artist, album) ?: return null
        return try {
            if (cached.isFile && cached.length() in 1..MAX_IMAGE_BYTES.toLong()) cached.readBytes() else null
        } catch (_: Exception) {
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun find(context: Context, artist: String, album: String): Bitmap? {
        if (artist.isBlank() || album.isBlank()) return null
        val directory = File(context.cacheDir, "online_artwork").apply { mkdirs() }
        // Artwork belongs to an album, so tracks from the same album share one cached cover.
        val key = hash("${normalize(artist)}|${normalize(album)}")
        val cached = File(directory, "$key.jpg")
        val noMatch = File(directory, "$key.miss")
        // A miss is cached briefly to avoid hammering public metadata services,
        // but it must expire so newly added releases can eventually be discovered.
        if (noMatch.exists()) {
            if (System.currentTimeMillis() - noMatch.lastModified() < 24L * 60L * 60L * 1000L) return null
            noMatch.delete()
        }
        if (cached.exists() && cached.length() in 1..(8L * 1024L * 1024L)) {
            val cachedBitmap = decodeCover(cached.absolutePath)
            if (cachedBitmap != null) return cachedBitmap
            cached.delete()
        } else if (cached.exists()) cached.delete()

        waitForMusicBrainzRateLimit()
        val query = "releasegroup:\"${escapeLucene(album)}\" AND artist:\"${escapeLucene(artist)}\""
        val searchUrl = Uri.parse("https://musicbrainz.org/ws/2/release-group/").buildUpon()
            .appendQueryParameter("query", query)
            .appendQueryParameter("fmt", "json")
            .appendQueryParameter("limit", "8")
            .build().toString()
        val json = getJson(searchUrl) ?: return null
        val results = json.optJSONArray("release-groups") ?: return null
        var releaseGroupId: String? = null
        var bestScore = -1
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val itemTitle = item.optString("title")
            val creditedArtist = artistCredit(item)
            if (normalize(itemTitle) != normalize(album) || normalize(creditedArtist) != normalize(artist)) continue
            val score = 2
            if (score > bestScore) {
                bestScore = score
                releaseGroupId = item.optString("id").takeIf { it.isNotBlank() }
            }
        }
        val mbid = releaseGroupId ?: run { noMatch.createNewFile(); return null }
        val imageBytes = getBytes("https://coverartarchive.org/release-group/$mbid/front-500")
            ?: run { noMatch.createNewFile(); return null }
        if (imageBytes.isEmpty() || imageBytes.size > MAX_IMAGE_BYTES) return null
        val bitmap = decodeCover(imageBytes) ?: return null
        try { cached.writeBytes(imageBytes) } catch (_: Exception) { }
        return bitmap
    }

    @Synchronized
    private fun waitForMusicBrainzRateLimit() {
        val now = System.currentTimeMillis()
        val wait = 1000L - (now - lastMusicBrainzRequestAt)
        if (lastMusicBrainzRequestAt > 0L && wait > 0L) {
            try { Thread.sleep(wait) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        lastMusicBrainzRequestAt = System.currentTimeMillis()
    }

    private fun artistCredit(item: JSONObject): String {
        val credits = item.optJSONArray("artist-credit") ?: return ""
        val result = StringBuilder()
        for (i in 0 until credits.length()) {
            val credit = credits.optJSONObject(i) ?: continue
            val creditedName = credit.optString("name")
            val artistName = credit.optJSONObject("artist")?.optString("name").orEmpty()
            val name = creditedName.ifBlank { artistName }
            if (name.isNotBlank()) result.append(name)
            result.append(credit.optString("joinphrase"))
        }
        return result.toString().trim()
    }

    private fun getJson(address: String): JSONObject? {
        val bytes = getBytes(address, "application/json") ?: return null
        return try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { null }
    }

    private fun getBytes(address: String, accept: String = "image/*"): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", accept)
            }
            if (connection.responseCode !in 200..299) return null
            val declaredLength = connection.contentLengthLong
            if (declaredLength > MAX_IMAGE_BYTES.toLong()) return null
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMAGE_BYTES) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun decodeCover(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 12000 || bounds.outHeight > 12000) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1400) sample *= 2
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun decodeCover(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 12000 || bounds.outHeight > 12000) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1400) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }


    private fun escapeLucene(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
