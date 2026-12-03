package io.github.andrealtb.coloroslyrics.provider.universal.api

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * LRCLIB (https://lrclib.net): a free, key-less lyric database with line-timed LRC.
 * Covers recent international releases that the Chinese catalogues often miss.
 *
 * Automatic matching first asks LRCLIB's own /api/get endpoint (server-side matching on title,
 * artist, album and duration), then falls back to a scored /api/search: candidates are judged
 * with the same [SongMatchScorer] the other sources use, so a loose "title ~ artist" hit never
 * wins. Instrumental entries and records without a synced lyric count as a miss, so the walk
 * continues to the next source.
 */
class LrclibSource(private val client: OkHttpClient) : LyricsSource {
    override val name: String = "lrclib"

    override fun fetchLyrics(query: TrackQuery): LyricResult? = runCatching {
        exactGet(query) ?: searchBest(query)
    }.getOrNull()

    override fun searchCandidates(query: String): List<SearchCandidate> = runCatching {
        val rows = searchByKeyword(query) ?: return emptyList()
        (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            SearchCandidate(
                id = row.optLong("id").takeIf { it > 0L }?.toString() ?: return@mapNotNull null,
                title = row.optString("trackName"),
                artist = row.optString("artistName"),
                album = row.optString("albumName"),
                source = SOURCE_LABEL,
                durationMs = rowDurationMs(row) ?: 0L,
                formatHint = if (row.optString("syncedLyrics").isBlank()) "" else LyricFormats.LRC
            )
        }
    }.getOrDefault(emptyList())

    override fun fetchLyricByCandidate(candidate: SearchCandidate): LyricResult? = runCatching {
        fetchById(candidate.id)
    }.getOrNull()

    /**
     * LRCLIB's own matcher: exact lookup on title/artist (+album/duration when the player
     * reported them), 404 when the catalogue has nothing close. The answer is still verified
     * with the shared scorer, because /api/get tolerates small spelling differences.
     */
    private fun exactGet(query: TrackQuery): LyricResult? {
        if (query.title.isBlank() || query.artist.isBlank()) return null
        val builder = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", query.title)
            .addQueryParameter("artist_name", query.artist)
        query.album?.takeIf { it.isNotBlank() }?.let { builder.addQueryParameter("album_name", it) }
        query.durationMs?.takeIf { it > 0L }?.let { builder.addQueryParameter("duration", (it / 1000L).toString()) }
        val row = httpGet(builder.build())?.let { body ->
            runCatching { JSONObject(body) }.getOrNull()
        } ?: return null
        if (!isUsable(row)) return null
        val score = SongMatchScorer.calculate(
            query.title, query.artist, query.durationMs,
            row.optString("trackName"), row.optString("artistName"), rowDurationMs(row)
        )
        if (score < VERIFY_THRESHOLD) return null
        return toResult(row)
    }

    /**
     * Scored catalogue search: structured track_name/artist_name first, the free-text index as
     * a fallback. Players that stuff "Artist - Title" into the title get a second pass with the
     * artist prefix removed.
     */
    private fun searchBest(query: TrackQuery): LyricResult? {
        for (title in titleVariants(query.title)) {
            val rows = (searchStructured(title, query.artist)?.takeIf { it.length() > 0 })
                ?: searchByKeyword(title)
                ?: continue
            var best: JSONObject? = null
            var bestScore = 0.0
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (!isUsable(row)) continue
                val score = SongMatchScorer.calculate(
                    title, query.artist, query.durationMs,
                    row.optString("trackName"), row.optString("artistName"),
                    rowDurationMs(row), rankIndex = index
                )
                if (score > bestScore) {
                    bestScore = score
                    best = row
                }
            }
            if (best != null && bestScore >= SEARCH_THRESHOLD) return toResult(best)
        }
        return null
    }

    private fun fetchById(recordId: String): LyricResult? {
        val body = httpGet("https://lrclib.net/api/get/$recordId".toHttpUrl()) ?: return null
        val row = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!isUsable(row)) return null
        return toResult(row)
    }

    private fun searchStructured(title: String, artist: String): JSONArray? {
        if (title.isBlank() || artist.isBlank()) return null
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", title)
            .addQueryParameter("artist_name", artist)
            .build()
        return httpGet(url)?.let { body -> runCatching { JSONArray(body) }.getOrNull() }
    }

    private fun searchByKeyword(keyword: String): JSONArray? {
        if (keyword.isBlank()) return null
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", keyword).build()
        return httpGet(url)?.let { body -> runCatching { JSONArray(body) }.getOrNull() }
    }

    private fun httpGet(url: HttpUrl): String? {
        val response = client.newCall(
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        ).execute()
        if (!response.isSuccessful) return null
        return response.body?.string()
    }

    /** "Artist - Title" uploads: also try the part after the dash as the bare title. */
    private fun titleVariants(title: String): List<String> {
        val trimmed = title.trim()
        val variants = mutableListOf(trimmed)
        if (trimmed.contains(" - ")) {
            trimmed.substringAfter(" - ").trim().takeIf { it.isNotBlank() }?.let(variants::add)
        }
        return variants.distinct()
    }

    private fun isUsable(row: JSONObject): Boolean =
        !row.optBoolean("instrumental") && row.optString("syncedLyrics").isNotBlank()

    private fun rowDurationMs(row: JSONObject): Long? =
        (row.optDouble("duration") * 1000).toLong().takeIf { it > 0L }

    private fun toResult(row: JSONObject): LyricResult {
        val synced = row.optString("syncedLyrics")
        return LyricResult(
            title = row.optString("trackName"),
            artist = row.optString("artistName"),
            lyric = synced,
            rawLyric = synced,
            source = "universal/lrclib",
            sourceTrackId = row.optLong("id").takeIf { it > 0L }?.toString(),
            format = LyricFormats.LRC
        )
    }

    private companion object {
        const val SOURCE_LABEL = "LRCLIB"
        const val USER_AGENT = "UniversalLyricsProvider/1.0"
        /** Floor for verifying a /api/get answer; the endpoint itself already matched the track. */
        const val VERIFY_THRESHOLD = 0.45
        /** Bar a free-text search hit must clear to be auto-bound. */
        const val SEARCH_THRESHOLD = 0.72
    }
}
