package com.goyda.player

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.net.URLEncoder

internal data class LyricsResult(
    val trackName: String,
    val artistName: String,
    val plainLyrics: String?,
    val syncedLyrics: String?,
    val sourceName: String = "LRCLIB"
)

internal object LyricsRepository {
    private const val PREFS = "lyrics_cache_v1"
    private const val USER_AGENT = "GoydaPlayer/0.8.14.11 (Android)"
    private data class Candidate(val score: Int, val result: LyricsResult)

    fun get(context: Context, title: String, artist: String, album: String, durationSeconds: Int, forceRefresh: Boolean = false, trackUri: Uri? = null): LyricsResult? {
        if (title.isBlank() || artist.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = cacheKey(title, artist, album, durationSeconds)
        if (forceRefresh) prefs.edit().remove(key).apply()
        val cached = prefs.getString(key, null)
        if (!cached.isNullOrBlank()) {
            try { fromJson(JSONObject(cached))?.let { return it } } catch (_: Exception) { }
        }

        // Local sidecar LRC is preferred because it can be edited by the user.
        val local = findLocalLrc(context, trackUri, title, artist)
        if (local != null) {
            prefs.edit().putString(key, toJson(local).toString()).apply()
            return local
        }

        // Search a cleaned metadata title first, then retry the untouched original title.
        // This only affects lookup queries; the library title and embedded tags stay unchanged.
        val searchTitles = buildList {
            val cleaned = cleanSearchTitle(title)
            if (cleaned.isNotBlank()) add(cleaned)
            if (title !in this) add(title)
        }
        for (searchTitle in searchTitles) {
            // Prefer accurate, time-synchronised results from LRCLIB first.
            val exact = Uri.parse("https://lrclib.net/api/get").buildUpon()
                .appendQueryParameter("track_name", searchTitle).appendQueryParameter("artist_name", artist)
                .apply {
                    if (album.isNotBlank()) appendQueryParameter("album_name", album)
                    if (durationSeconds in 1..3600) appendQueryParameter("duration", durationSeconds.toString())
                }.build().toString()
            val lrclib = (requestJson(exact) as? JSONObject)?.let { fromJson(it) }
                ?: searchLrclib(searchTitle, artist, album, durationSeconds)
            if (lrclib != null) return cache(prefs, key, lrclib)

            // Licensed Musixmatch API is optional and requires the user's own API key.
            val musixmatchKey = prefs.getString("musixmatch_api_key", null)?.trim().orEmpty()
            if (musixmatchKey.isNotEmpty()) {
                searchMusixmatch(searchTitle, artist, musixmatchKey)?.let { return cache(prefs, key, it) }
            }

            // Genius official API finds the matching song; lyrics are read from its public song page.
            val geniusToken = prefs.getString("genius_access_token", null)?.trim().orEmpty()
            if (geniusToken.isNotEmpty()) {
                searchGenius(searchTitle, artist, geniusToken)?.let { return cache(prefs, key, it) }
            }

            // Community-facing endpoints below are unofficial and may change or rate-limit.
            searchNetease(searchTitle, artist, durationSeconds)?.let { return cache(prefs, key, it) }
            searchKugou(searchTitle, artist, durationSeconds)?.let { return cache(prefs, key, it) }
            searchQqMusic(searchTitle, artist)?.let { return cache(prefs, key, it) }
            searchLyricsOvh(artist, searchTitle)?.let { return cache(prefs, key, it) }
        }
    }

    fun saveMusixmatchApiKey(context: Context, apiKey: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("musixmatch_api_key", apiKey.trim()).apply()
    }

    private fun cache(prefs: android.content.SharedPreferences, key: String, result: LyricsResult): LyricsResult {
        prefs.edit().putString(key, toJson(result).toString()).apply()
        return result
    }

    private fun findLocalLrc(context: Context, trackUri: Uri?, title: String, artist: String): LyricsResult? {
        if (trackUri == null) return null
        return try {
            var path: String? = trackUri.path?.takeIf { trackUri.scheme == "file" }
            if (path == null && trackUri.scheme == "content") {
                context.contentResolver.query(trackUri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) path = cursor.getString(0)
                }
            }
            val audio = path?.let(::File) ?: return null
            val base = audio.nameWithoutExtension
            val candidates = listOf(File(audio.parentFile, "$base.lrc"), File(audio.parentFile, "$title.lrc"), File(audio.parentFile, "$artist - $title.lrc"))
            val file = candidates.distinctBy { it.absolutePath }.firstOrNull { it.isFile && it.canRead() } ?: return null
            val lrc = file.readText(Charsets.UTF_8).trim()
            if (lrc.isBlank()) return null
            val synced = lrc.takeIf { hasLrcTags(it) }
            LyricsResult(title, artist, stripLrc(lrc), synced, "Локальный LRC")
        } catch (_: Exception) { null }
    }

    private fun searchLrclib(title: String, artist: String, album: String, duration: Int): LyricsResult? {
        val url = Uri.parse("https://lrclib.net/api/search").buildUpon()
            .appendQueryParameter("track_name", title).appendQueryParameter("artist_name", artist)
            .apply { if (album.isNotBlank()) appendQueryParameter("album_name", album) }.build().toString()
        val array = requestJson(url) as? JSONArray ?: return null
        val candidates = mutableListOf<Candidate>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val result = fromJson(obj) ?: continue
            val score = matchScore(title, artist, album, duration, result.trackName, result.artistName, obj.optString("albumName"), obj.optInt("duration"))
            if (score >= 4) candidates.add(Candidate(score, result))
        }
        return candidates.maxByOrNull { it.score }?.result
    }

    private fun searchMusixmatch(title: String, artist: String, apiKey: String): LyricsResult? {
        return try {
            val search = Uri.parse("https://api.musixmatch.com/ws/1.1/track.search").buildUpon()
                .appendQueryParameter("apikey", apiKey).appendQueryParameter("q_track", title)
                .appendQueryParameter("q_artist", artist).appendQueryParameter("page_size", "5")
                .appendQueryParameter("s_track_rating", "desc").build().toString()
            val root = requestJson(search) as? JSONObject ?: return null
            val list = root.optJSONObject("message")?.optJSONObject("body")?.optJSONObject("track_list")?.optJSONArray("track_list") ?: return null
            for (i in 0 until list.length()) {
                val track = list.optJSONObject(i)?.optJSONObject("track") ?: continue
                val trackName = track.optString("track_name")
                val artistName = track.optString("artist_name")
                if (matchScore(title, artist, "", 0, trackName, artistName, "", 0) < 4) continue
                val id = track.optLong("track_id")
                if (id <= 0L) continue
                val lyricUrl = Uri.parse("https://api.musixmatch.com/ws/1.1/track.lyrics.get")
                    .buildUpon().appendQueryParameter("apikey", apiKey).appendQueryParameter("track_id", id.toString()).build().toString()
                val lyricRoot = requestJson(lyricUrl) as? JSONObject ?: continue
                val lyrics = lyricRoot.optJSONObject("message")?.optJSONObject("body")?.optJSONObject("lyrics")?.optString("lyrics_body").orEmpty().trim()
                if (lyrics.isNotBlank()) return LyricsResult(trackName, artistName, lyrics, null, "Musixmatch")
            }
            null
        } catch (_: Exception) { null }
    }

    fun saveGeniusAccessToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("genius_access_token", token.trim()).apply()
    }

    private fun searchGenius(title: String, artist: String, accessToken: String): LyricsResult? {
        return try {
            val searchUrl = Uri.parse("https://api.genius.com/search").buildUpon()
                .appendQueryParameter("q", "$artist $title").build().toString()
            val root = requestJson(searchUrl, mapOf("Authorization" to "Bearer $accessToken")) as? JSONObject ?: return null
            val hits = root.optJSONObject("response")?.optJSONArray("hits") ?: return null
            val candidates = mutableListOf<Pair<Int, Pair<String, String>>>()
            val pages = mutableListOf<Pair<Int, String>>()
            for (i in 0 until hits.length()) {
                val result = hits.optJSONObject(i)?.optJSONObject("result") ?: continue
                val trackName = result.optString("title")
                val artistName = result.optJSONObject("primary_artist")?.optString("name").orEmpty()
                val score = matchScore(title, artist, "", 0, trackName, artistName, "", 0)
                val page = result.optString("url")
                if (score >= 4 && page.startsWith("https://genius.com/")) {
                    candidates.add(score to (trackName to artistName))
                    pages.add(score to page)
                }
            }
            for ((_, page) in pages.sortedByDescending { it.first }) {
                val html = requestText(page) ?: continue
                val lyrics = extractGeniusLyrics(html) ?: continue
                val best = candidates.sortedByDescending { it.first }.firstOrNull()?.second ?: (title to artist)
                return LyricsResult(best.first, best.second, lyrics, null, "Genius")
            }
            null
        } catch (_: Exception) { null }
    }

    private fun requestText(address: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 7000; readTimeout = 12000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36")
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) { null } finally { connection?.disconnect() }
    }

    private fun extractGeniusLyrics(html: String): String? {
        val marker = "data-lyrics-container"
        var from = 0
        val chunks = mutableListOf<String>()
        while (true) {
            val markerAt = html.indexOf(marker, from, ignoreCase = true)
            if (markerAt < 0) break
            val openEnd = html.indexOf('>', markerAt)
            if (openEnd < 0) break
            var depth = 1
            var pos = openEnd + 1
            val start = pos
            while (pos < html.length && depth > 0) {
                val nextOpen = html.indexOf("<div", pos, ignoreCase = true)
                val nextClose = html.indexOf("</div", pos, ignoreCase = true)
                if (nextClose < 0) break
                if (nextOpen >= 0 && nextOpen < nextClose) {
                    depth++
                    pos = html.indexOf('>', nextOpen).let { if (it < 0) html.length else it + 1 }
                } else {
                    depth--
                    if (depth == 0) {
                        chunks.add(html.substring(start, nextClose))
                        pos = nextClose + 6
                    } else {
                        pos = html.indexOf('>', nextClose).let { if (it < 0) html.length else it + 1 }
                    }
                }
            }
            from = (pos + 1).coerceAtMost(html.length)
        }
        if (chunks.isEmpty()) return null
        val decoded = chunks.joinToString("\n")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</p>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'")
            .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("\n{3,}"), "\n\n").trim()
        return decoded.takeIf { it.length > 30 }
    }

    private fun searchNetease(title: String, artist: String, duration: Int): LyricsResult? {
        return try {
            val keyword = URLEncoder.encode("$artist $title", "UTF-8")
            val searchUrl = "https://music.163.com/api/search/get?s=$keyword&type=1&limit=8"
            val root = requestJson(searchUrl, mapOf("Referer" to "https://music.163.com/")) as? JSONObject ?: return null
            val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return null
            val candidates = mutableListOf<Candidate>()
            for (i in 0 until songs.length()) {
                val song = songs.optJSONObject(i) ?: continue
                val name = song.optString("name")
                val artists = song.optJSONArray("artists") ?: song.optJSONArray("ar") ?: JSONArray()
                val artistName = (0 until artists.length()).mapNotNull { artists.optJSONObject(it)?.optString("name") }.joinToString(", ")
                val score = matchScore(title, artist, "", duration, name, artistName, "", song.optInt("duration") / 1000)
                if (score < 4) continue
                val id = song.optLong("id")
                val lyricUrl = "https://music.163.com/api/song/lyric?id=$id&lv=1&tv=1"
                val lyricRoot = requestJson(lyricUrl, mapOf("Referer" to "https://music.163.com/")) as? JSONObject ?: continue
                val lyric = lyricRoot.optJSONObject("lrc")?.optString("lyric").orEmpty()
                val translated = lyricRoot.optJSONObject("tlyric")?.optString("lyric").orEmpty()
                val best = lyric.ifBlank { translated }.takeIf { it.isNotBlank() } ?: continue
                candidates.add(Candidate(score, LyricsResult(name, artistName, stripLrc(best), best.takeIf { hasLrcTags(it) }, "NetEase Cloud Music")))
            }
            candidates.maxByOrNull { it.score }?.result
        } catch (_: Exception) { null }
    }

    private fun searchKugou(title: String, artist: String, duration: Int): LyricsResult? {
        return try {
            val keyword = URLEncoder.encode("$artist $title", "UTF-8")
            val searchUrl = "https://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$keyword&page=1&pagesize=8"
            val root = requestJson(searchUrl) as? JSONObject ?: return null
            val songs = root.optJSONObject("data")?.optJSONArray("info") ?: return null
            val candidates = mutableListOf<Candidate>()
            for (i in 0 until songs.length()) {
                val song = songs.optJSONObject(i) ?: continue
                val name = song.optString("songname")
                val singer = song.optString("singername")
                val hash = song.optString("hash")
                val score = matchScore(title, artist, "", duration, name, singer, "", song.optInt("duration"))
                if (score < 4 || hash.isBlank()) continue
                val query = URLEncoder.encode("$singer $name", "UTF-8")
                val lookup = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$query&duration=${song.optInt("duration")}&hash=$hash"
                val lyricSearch = requestJson(lookup) as? JSONObject ?: continue
                val candidatesArray = lyricSearch.optJSONArray("candidates") ?: continue
                for (j in 0 until candidatesArray.length()) {
                    val lyric = candidatesArray.optJSONObject(j) ?: continue
                    val id = lyric.optString("id")
                    val access = lyric.optString("accesskey")
                    if (id.isBlank() || access.isBlank()) continue
                    val download = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$access&fmt=lrc&charset=utf8"
                    val data = requestJson(download) as? JSONObject ?: continue
                    val encoded = data.optString("content")
                    val decoded = try { String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8) } catch (_: Exception) { "" }
                    if (decoded.isNotBlank()) {
                        val synced = decoded.takeIf { hasLrcTags(it) }
                        candidates.add(Candidate(score, LyricsResult(name, singer, stripLrc(decoded), synced, "KuGou")))
                        break
                    }
                }
            }
            candidates.maxByOrNull { it.score }?.result
        } catch (_: Exception) { null }
    }

    private fun searchQqMusic(title: String, artist: String): LyricsResult? {
        return try {
            val keyword = URLEncoder.encode("$artist $title", "UTF-8")
            val searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=1&n=8&w=$keyword"
            val root = requestJson(searchUrl, mapOf("Referer" to "https://y.qq.com/")) as? JSONObject ?: return null
            val songs = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return null
            val candidates = mutableListOf<Candidate>()
            for (i in 0 until songs.length()) {
                val song = songs.optJSONObject(i) ?: continue
                val name = song.optString("songname")
                val singers = song.optJSONArray("singer") ?: JSONArray()
                val singer = (0 until singers.length()).mapNotNull { singers.optJSONObject(it)?.optString("name") }.joinToString(", ")
                val mid = song.optString("songmid")
                val score = matchScore(title, artist, "", 0, name, singer, "", 0)
                if (score < 4 || mid.isBlank()) continue
                val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1"
                val lyricRoot = requestJson(lyricUrl, mapOf("Referer" to "https://y.qq.com/")) as? JSONObject ?: continue
                val raw = lyricRoot.optString("lyric")
                if (raw.isBlank()) continue
                val synced = raw.takeIf { hasLrcTags(it) }
                candidates.add(Candidate(score, LyricsResult(name, singer, stripLrc(raw), synced, "QQ Music")))
            }
            candidates.maxByOrNull { it.score }?.result
        } catch (_: Exception) { null }
    }

    private fun searchLyricsOvh(artist: String, title: String): LyricsResult? {
        val address = Uri.parse("https://api.lyrics.ovh/v1").buildUpon()
            .appendPath(artist.trim()).appendPath(title.trim()).build().toString()
        val response = requestJson(address) as? JSONObject ?: return null
        val lyrics = response.optString("lyrics", "").trim()
        if (lyrics.isBlank() || lyrics == "null") return null
        return LyricsResult(title, artist, lyrics, null, "Lyrics.ovh")
    }

    /**
     * Removes obvious download-site / encoding annotations from a title for lyric lookup.
     * Parenthesized text is preserved unless it clearly looks like technical or source metadata,
     * so meaningful title parts such as "(Live)" are not blindly discarded.
     */
    private fun cleanSearchTitle(original: String): String {
        var value = original.trim()
        val metadata = Regex(
            "(?i)(https?://|www\\\\.|\\\\.(com|ru|net|org|io|cc|me)\\\\b|\\\\b(download(ed)?|скачано|загрузка|источник|source|rip|bitrate|kbps|mbps|320k|128k|flac|mp3|wav|aac|ogg|opus|m4a|\\\\d{2,3}\\\\s*kbps)\\\\b)"
        )
        value = Regex("[\\\\(\\\\[\\\\{]([^\\\\)\\\\]\\\\}]+)[\\\\)\\\\]\\\\}]").replace(value) { match ->
            if (metadata.containsMatchIn(match.groupValues[1])) " " else match.value
        }
        value = Regex("(?i)https?://\\\\S+|www\\\\.\\\\S+").replace(value, " ")
        value = Regex("(?i)\\\\b(downloaded from|скачано с|загружено с|источник:?)\\\\s+\\\\S+").replace(value, " ")
        value = value.replace(Regex("[\\\\s_]+"), " ")
            .replace(Regex("^[\\\\s\\\\-–—|·•]+|[\\\\s\\\\-–—|·•]+$"), "")
            .trim()
        return value
    }

    private fun matchScore(title: String, artist: String, album: String, duration: Int, candidateTitle: String, candidateArtist: String, candidateAlbum: String, candidateDuration: Int): Int {
        val t = normalize(title); val ct = normalize(candidateTitle)
        val a = normalize(artist); val ca = normalize(candidateArtist)
        if (t.isBlank() || a.isBlank() || ct.isBlank() || ca.isBlank()) return 0
        val titleMatch = t == ct || t in ct || ct in t
        val artistMatch = a == ca || a in ca || ca in a
        if (!titleMatch || !artistMatch) return 0
        if (duration > 0 && candidateDuration > 0 && kotlin.math.abs(duration - candidateDuration) > 12) return 0
        return 4 + (if (t == ct) 2 else 0) + (if (a == ca) 2 else 0) +
            (if (album.isNotBlank() && normalize(album) == normalize(candidateAlbum)) 1 else 0) +
            (if (duration > 0 && candidateDuration > 0) 1 else 0)
    }

    private fun requestJson(address: String, headers: Map<String, String> = emptyMap()): Any? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(address).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 7000; readTimeout = 10000
                setRequestProperty("User-Agent", USER_AGENT); setRequestProperty("Accept", "application/json")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            val code = connection.responseCode
            if (code !in 200..299) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            val jsonStart = body.indexOf('{')
            val jsonEnd = body.lastIndexOf('}')
            val clean = if (jsonStart >= 0 && jsonEnd > jsonStart) body.substring(jsonStart, jsonEnd + 1) else body
            when { clean.startsWith("[") -> JSONArray(clean); clean.startsWith("{") -> JSONObject(clean); else -> null }
        } catch (_: Exception) { null } finally { connection?.disconnect() }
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
        put("trackName", result.trackName); put("artistName", result.artistName)
        put("plainLyrics", result.plainLyrics ?: JSONObject.NULL)
        put("syncedLyrics", result.syncedLyrics ?: JSONObject.NULL)
        put("sourceName", result.sourceName)
    }

    private fun hasLrcTags(value: String): Boolean = Regex("\\[\\d{1,2}:\\d{2}").containsMatchIn(value)

    private fun stripLrc(value: String): String = value.lineSequence()
        .map { it.replace(Regex("^\\s*\\[\\d{1,2}:\\d{2}(?:\\.\\d{1,3})?\\]"), "").trim() }
        .filter { it.isNotBlank() }.joinToString("\n")

    private fun cacheKey(title: String, artist: String, album: String, duration: Int): String {
        val raw = "${normalize(title)}|${normalize(artist)}|${normalize(album)}|$duration"
        return "lyrics_" + MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun normalize(value: String): String = value.trim().lowercase()
        .replace('ё', 'е').replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        .replace(Regex("\\s+"), " ")
}
