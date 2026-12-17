package com.arzx.music

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object PlaylistImport {
    data class Wanted(val title: String, val artist: String, val duration: Int)
    data class Fetched(val title: String, val cover: String?, val tracks: List<Wanted>)
    data class Result(
        val playlist: Playlist?,
        val matched: Int,
        val unmatched: List<Wanted>,
        val cancelled: Boolean,
    )

    private val idPattern = Regex("^[A-Za-z0-9]{22}$")
    private val linkPattern =
        Regex("""open\.spotify\.com/(?:intl-[a-z]{2}/)?(?:embed/)?playlist/([A-Za-z0-9]{22})""")
    private val uriPattern = Regex("""spotify:playlist:([A-Za-z0-9]{22})""")
    private val nextDataPattern =
        Regex("""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)

    fun playlistId(source: String): String? {
        val s = source.trim()
        if (idPattern.matches(s)) return s
        return linkPattern.find(s)?.groupValues?.get(1)
            ?: uriPattern.find(s)?.groupValues?.get(1)
    }

    fun parseEmbed(html: String): Fetched {
        val json = nextDataPattern.find(html)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("no playlist data")
        val entity = JSONObject(json)
            .getJSONObject("props").getJSONObject("pageProps")
            .getJSONObject("state").getJSONObject("data").getJSONObject("entity")
        val list = entity.optJSONArray("trackList")
        val tracks = ArrayList<Wanted>()
        if (list != null) {
            for (i in 0 until minOf(list.length(), 100)) {
                val t = list.optJSONObject(i) ?: continue
                val title = t.optString("title").trim()
                if (title.isEmpty()) continue
                tracks += Wanted(
                    title,
                    t.optString("subtitle").replace('\u00A0', ' ').trim(),
                    (t.optLong("duration") / 1000).toInt(),
                )
            }
        }
        val cover = entity.optJSONObject("coverArt")
            ?.optJSONArray("sources")?.optJSONObject(0)?.optString("url")
            ?.takeIf { it.startsWith("https://") }
        val title = entity.optString("name").ifEmpty { entity.optString("title") }
            .ifEmpty { "Imported playlist" }
        return Fetched(title, cover, tracks)
    }

    fun fetch(source: String): Fetched {
        val id = playlistId(source) ?: throw IllegalArgumentException("not a playlist link")
        val conn = URL("https://open.spotify.com/embed/playlist/$id")
            .openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")
        try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("fetch failed")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (out.size() + n > 2_000_000) throw IllegalStateException("too large")
                    out.write(chunk, 0, n)
                }
            }
            return parseEmbed(out.toString(Charsets.UTF_8.name()))
        } finally {
            conn.disconnect()
        }
    }

    fun import(
        ctx: android.content.Context,
        source: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, Int, String) -> Unit,
    ): Result {
        val fetched = fetch(source)
        val matched = ArrayList<Track>()
        val unmatched = ArrayList<Wanted>()
        fetched.tracks.forEachIndexed { index, wanted ->
            if (isCancelled()) return Result(null, matched.size, unmatched, true)
            onProgress(index + 1, fetched.tracks.size, wanted.title)
            val found = try {
                YoutubeSource.searchSongs("${wanted.artist} ${wanted.title}".trim(), 5).tracks
            } catch (_: Exception) {
                emptyList()
            }
            val best = found.firstOrNull {
                wanted.duration == 0 || it.duration == 0 ||
                    kotlin.math.abs(it.duration - wanted.duration) <= 20
            } ?: found.firstOrNull()
            if (best != null && matched.none { trackKey(it) == trackKey(best) }) {
                matched += best
            } else if (best == null) {
                unmatched += wanted
            }
        }
        if (matched.isEmpty()) return Result(null, 0, unmatched, false)
        val playlist = Playlists.create(ctx, fetched.title)
        Playlists.setTracks(ctx, playlist.id, matched)
        fetched.cover?.let { Playlists.setCover(ctx, playlist.id, it) }
        return Result(Playlists.get(ctx, playlist.id), matched.size, unmatched, false)
    }
}
