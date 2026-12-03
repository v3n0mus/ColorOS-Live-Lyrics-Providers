package io.github.andrealtb.coloroslyrics.provider.universal.api

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * LRCLIB (https://lrclib.net): a free, key-less lyric database with line-timed LRC.
 * Covers recent international releases that the Chinese catalogues often miss.
 *
 * Records are matched with the same [SongMatchScorer] the other sources use, so the player's
 * duration (when reported) decides between remixes and album versions. Instrumental entries
 * and records without a synced lyric count as a miss, letting the next source try.
 */
class LrclibSource(private val client: OkHttpClient) : LyricsSource {
    override val name: String = "lrclib"

    private val idCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun fetchLyrics(query: TrackQuery): LyricResult? = runCatching {
        val key = "${query.title.trim().lowercase()}|${query.artist.trim().lowercase()}|${query.durationMs ?: 0L}"
        val recordId = idCache[key] ?: searchBestRecordId(query)?.also { idCache[key] = it } ?: return null
        fetchById(recordId)
    }.getOrNull()

    override fun searchCandidates(query: String): List<SearchCandidate> = runCatching {
        val rows = search(query) ?: return emptyList()
        (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            SearchCandidate(
                id = row.optLong("id").takeIf { it > 0L }?.toString() ?: return@mapNotNull null,
                title = row.optString("trackName"),
                artist = row.optString("artistName"),
                album = row.optString("albumName"),
                source = SOURCE_LABEL,
                durationMs = (row.optDouble("duration") * 1000).toLong(),
                formatHint = if (row.optString("syncedLyrics").isBlank()) "" else LyricFormats.LRC
            )
        }
    }.getOrDefault(emptyList())

    override fun fetchLyricByCandidate(candidate: SearchCandidate): LyricResult? = runCatching {
        fetchById(candidate.id)
    }.getOrNull()

    private fun searchBestRecordId(query: TrackQuery): String? {
        val rows = search("${query.title} ${query.artist}".trim()) ?: return null
        var bestId: String? = null
        var bestScore = 0.0
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val durationMs = (row.optDouble("duration") * 1000).toLong().takeIf { it > 0L }
            val score = SongMatchScorer.calculate(
                query.title, query.artist, query.durationMs,
                row.optString("trackName"), row.optString("artistName"),
                durationMs,
                rankIndex = index
            )
            if (score > bestScore) {
                bestScore = score
                bestId = row.optLong("id").takeIf { it > 0L }?.toString()
            }
        }
        return bestId.takeIf { bestScore >= MATCH_THRESHOLD }
    }

    private fun fetchById(recordId: String): LyricResult? {
        val url = "https://lrclib.net/api/get/$recordId".toHttpUrl()
        val response = client.newCall(
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        ).execute()
        if (!response.isSuccessful) return null
        val row = JSONObject(response.body?.string().orEmpty())
        if (row.optBoolean("instrumental")) return null
        val synced = row.optString("syncedLyrics")
        if (synced.isBlank()) return null
        return LyricResult(
            title = row.optString("trackName"),
            artist = row.optString("artistName"),
            lyric = synced,
            rawLyric = synced,
            source = "universal/lrclib",
            sourceTrackId = recordId,
            format = LyricFormats.LRC
        )
    }

    private fun search(query: String): JSONArray? {
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query).build()
        val response = client.newCall(
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        ).execute()
        if (!response.isSuccessful) return null
        return JSONArray(response.body?.string().orEmpty())
    }

    private companion object {
        const val SOURCE_LABEL = "LRCLIB"
        const val USER_AGENT = "UniversalLyricsProvider/1.0"
        const val MATCH_THRESHOLD = 0.72
    }
}
