package com.goyda.player

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal data class LyricsResult(
    val trackName: String,
    val artistName: String,
    val plainLyrics: String?,
    val syncedLyrics: String?,
    val sourceName: String = "LRCLIB"
)

internal object LyricsRepository {
    private const val PREFS = "lyrics_cache_v1"
    private const val USER_AGENT = "GoydaPlayer/0.6.5.2 (https://github.com/bogdanpleshkov155-afk/goyda-plaer)"

    fun get(context: Context, title: String, artist: String, album: String, durationSeconds: Int, forceRefresh: Boolean = false): LyricsResult? {
        if (title.isBlank() || artist.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = cacheKey(title, artist, album, durationSeconds)
        if (forceRefresh) prefs.edit().putString(key, "").apply()
        val cached = prefs.getString(key, null)
        if (!cached.isNullOrBlank()) {
            try {
                val cachedResult = fromJson(JSONObject(cached))
                if (cachedResult != null) return cachedResult
            } catch (_: Exception) { }
        }

        val exact = Uri.parse("https://lrclib.net/api/get").buildUpon()
            .appendQueryParameter("track_name", title)
            .appendQueryParameter("artist_name", artist)
            .apply {
                if (album.isNotBlank()) appendQueryParameter("album_name", album)
                if (durationSeconds in 1..3600) appendQueryParameter("duration", durationSeconds.toString())
            }.build().toString()
        val exactResult = requestJson(exact)?.let { json ->
            if (json is JSONObject) fromJson(json) else null
        }
        // Primary source: LRCLIB (plain + time-synced LRC).
        val lrclibResult = exactResult ?: searchFallback(title, artist, album, durationSeconds)
        // Fallback: lyrics.ovh, whose backend aggregates several lyric providers.
        val result = lrclibResult ?: searchLyricsOvh(artist, title)
        if (result != null) {
            prefs.edit().putString(key, toJson(result).toString()).apply()
        }
        return result
    }

    private fun searchLyricsOvh(artist: String, title: String): LyricsResult? {
        val address = Uri.parse("https://api.lyrics.ovh/v1").buildUpon()
            .appendPath(artist.trim())
            .appendPath(title.trim())
            .build().toString()
        val response = requestJson(address) as? JSONObject ?: return null
        val lyrics = response.optString("lyrics", "").trim()
        if (lyrics.isBlank() || lyrics == "null") return null
        return LyricsResult(
            trackName = title,
            artistName = artist,
            plainLyrics = lyrics,
            syncedLyrics = null,
            sourceName = "Lyrics.ovh"
        )
    }

    private fun searchFallback(title: String, artist: String, album: String, duration: Int): LyricsResult? {
        val url = Uri.parse("https://lrclib.net/api/search").buildUpon()
            .appendQueryParameter("track_name", title)
            .appendQueryParameter("artist_name", artist)
            .apply { if (album.isNotBlank()) appendQueryParameter("album_name", album) }
            .build().toString()
        val array = requestJson(url) as? JSONArray ?: return null
        val candidates = mutableListOf<Pair<Int, LyricsResult>>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val candidate = fromJson(obj) ?: continue
            val titleMatch = normalize(candidate.trackName) == normalize(title)
            val artistMatch = normalize(candidate.artistName) == normalize(artist)
            if (!titleMatch || !artistMatch) continue
            val candidateDuration = obj.optInt("duration", 0)
            if (duration > 0 && candidateDuration > 0 && (duration - candidateDuration).let { if (it < 0) -it else it } > 5) continue
            val score = (if (titleMatch) 2 else 0) + (if (artistMatch) 2 else 0) +
                (if (album.isNotBlank() && normalize(obj.optString("albumName")) == normalize(album)) 1 else 0)
            candidates.add(score to candidate)
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun requestJson(address: String): Any? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 15000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = connection.responseCode
            if (code !in 200..299) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun fromJson(obj: JSONObject): LyricsResult? {
        val title = obj.optString("trackName", obj.optString("name", ""))
        val artist = obj.optString("artistName", "")
        val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        if (title.isBlank() || (plain == null && synced == null)) return null
        return LyricsResult(title, artist, plain, synced, obj.optString("sourceName", "LRCLIB"))
    }

    private fun toJson(result: LyricsResult) = JSONObject().apply {
        put("trackName", result.trackName)
        put("artistName", result.artistName)
        put("plainLyrics", result.plainLyrics ?: JSONObject.NULL)
        put("syncedLyrics", result.syncedLyrics ?: JSONObject.NULL)
        put("sourceName", result.sourceName)
    }

    private fun cacheKey(title: String, artist: String, album: String, duration: Int): String {
        val raw = "${normalize(title)}|${normalize(artist)}|${normalize(album)}|$duration"
        return "lyrics_" + MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun normalize(value: String): String = value.trim().lowercase()
        .replace(Regex("\\s+"), " ")
}
