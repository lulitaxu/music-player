package com.arzx.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One line of synchronized (LRC) lyrics. */
data class LyriTimber(val timeMs: Long, val text: String)

/**
 * Lyrics for a track. [synced] is non-null only when a provider
 * returned real LRC timing — timing is NEVER fabricated. Plain
 * lyrics carry lines with no timing and the UI labels them
 * "not synchronized".
 */
data class LyricsData(
    val synced: List<LyriTimber>?,
    val plainLines: List<String>,
    val source: String,
    val instrumental: Boolean = false
)

/**
 * Lyrics engine with a provider fallback chain (v5.1 cascade):
 *
 *   LRCLIB /api/get on NORMALIZED title+artist+duration
 *   → LRCLIB /api/search (normalized; candidate must pass a title-
 *     similarity gate, then synced > similarity > closest duration)
 *   → LRCLIB /api/search on the RAW title (last LRCLIB attempt)
 *   → lyrics.ovh (plain only; normalized, then raw)
 *   → null (the UI says "Lyrics unavailable", honestly — and prints
 *     [lastReport], the per-provider outcomes of the last fetch, so
 *     a failure screenshot names the layer that failed)
 *
 * Normalization exists because YouTube Music metadata defeats exact
 * matching: titles carry "(Official Video)" / "[Official Audio]" /
 * "(Lyrics)" suffixes and featuring credits, artists arrive as
 * "Sia - Topic". /api/get never sends album_name: YouTube tracks
 * routinely lack album metadata and an empty required param would
 * kill the match.
 *
 * Contracts verified live from the sandbox on 2026-11-06:
 * LRCLIB returns {trackName, artistName, duration, instrumental,
 * plainLyrics, syncedLyrics}; /api/get answers 404
 * {"name":"TrackNotFound"} on a miss. lyrics.ovh answers
 * {"lyrics": "..."} or an error object.
 *
 * Every request carries an identifying User-Agent (LRCLIB's API
 * etiquette: anonymous/default agents get throttled or refused).
 *
 * Positive results are cached per track under filesDir/lyrics;
 * misses are cached for 7 days so re-opening a lyrics-less track
 * doesn't re-hammer the providers. Cache entries are versioned —
 * v5's pre-normalization misses do not suppress the new cascade.
 * All functions do network/disk work: background thread only,
 * except [cacheBytes]/[clearCache].
 */
object Lyrics {
    private const val UA = "arzxsh/0.6.0 (personal music player; github.com/lulitaxu/music-player)"
    private const val MISS_TTL_MS = 7L * 24 * 3600 * 1000

    /** A miss caused by every provider THROWING (offline, DNS,
     *  provider down) is not knowledge — it expires in an hour
     *  instead of suppressing retries for a week (0.6.13). */
    private const val FAIL_MISS_TTL_MS = 3600 * 1000L

    /** Positive results expire too (0.6.13): a wrong search-gate
     *  match used to be permanent until a manual cache clear.
     *  0.6.20 exception: entries pinned at write time (the track
     *  was downloaded) never expire — see writeCache/readCache. */
    private const val HIT_TTL_MS = 90L * 24 * 3600 * 1000
    private const val MAX_CACHE_FILES = 1000
    private const val CACHE_VER = 2

    /** Per-provider outcomes of the most recent [fetch], for the
     *  lyrics screen's printed diagnosis. */
    @Volatile
    var lastReport: String = ""
        private set

    private fun dir(ctx: Context): File = File(ctx.filesDir, "lyrics").apply { mkdirs() }

    private fun cacheFile(ctx: Context, track: Track): File {
        // Audit 2026-11-11: the sanitized key is lossy — two ids
        // differing only in stripped characters used to share one
        // lyrics file (wrong lyrics, and one track's removal took
        // the other's pinned entry). Append the same SHA-256
        // keyHash suffix Downloads.kt uses for audio files. Files
        // written under the old name are simply orphaned cache and
        // are re-fetched on demand.
        val rawKey = Downloads.key(track)
        val keyHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(rawKey.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
        return File(
            dir(ctx),
            rawKey.replace(Regex("[^A-Za-z0-9_-]"), "_") + "-" + keyHash + ".json"
        )
    }

    fun cacheBytes(ctx: Context): Long =
        dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L

    fun clearCache(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
    }

    /** Cache read: a stored result, a still-valid miss (null data,
     *  [miss] true), or no cache entry at all ([miss] false).
     *  Entries from older cache versions are ignored entirely. */
    private data class Cached(val data: LyricsData?, val miss: Boolean, val report: String? = null)

    private fun readCache(ctx: Context, track: Track): Cached? {
        val f = cacheFile(ctx, track)
        if (!f.exists()) return null
        return try {
            val o = JSONObject(f.readText())
            if (o.optInt("ver") != CACHE_VER) return null
            val rep = o.optString("rep", "").takeIf { it.isNotEmpty() }
            if (o.optBoolean("miss")) {
                val ttl = if (o.optBoolean("failMiss")) FAIL_MISS_TTL_MS else MISS_TTL_MS
                val fresh = System.currentTimeMillis() - o.optLong("ts") < ttl
                if (fresh) Cached(null, miss = true, report = rep) else null
            } else if (!o.optBoolean("pin") &&
                System.currentTimeMillis() - o.optLong("ts") > HIT_TTL_MS
            ) {
                // Stale hit (pre-0.6.13 entries carry no ts and
                // read as epoch 0 — they expire here too, once).
                // 0.6.20: a PINNED hit — the lyrics of a track
                // that was downloaded when they were written —
                // never expires: an offline play months later
                // must still find its synced lines.
                null
            } else {
                val syncedArr = o.optJSONArray("synced")
                val synced = syncedArr?.let { arr ->
                    List(arr.length()) { i ->
                        val lo = arr.getJSONObject(i)
                        LyriTimber(lo.getLong("t"), lo.getString("x"))
                    }
                }
                val plainArr = o.optJSONArray("plain") ?: JSONArray()
                Cached(
                    LyricsData(
                        synced = synced,
                        plainLines = List(plainArr.length()) { plainArr.getString(it) },
                        source = o.optString("source", "LRCLIB"),
                        instrumental = o.optBoolean("instrumental")
                    ),
                    miss = false,
                    report = rep
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeCache(
        ctx: Context,
        track: Track,
        data: LyricsData?,
        report: String = "",
        failMiss: Boolean = false
    ) {
        try {
            val o = JSONObject()
            o.put("ver", CACHE_VER)
            o.put("ts", System.currentTimeMillis())
            if (report.isNotEmpty()) o.put("rep", report)
            if (data == null) {
                o.put("miss", true)
                if (failMiss) o.put("failMiss", true)
            } else {
                // 0.6.20: a HIT for a track that is DOWNLOADED at
                // write time is pinned — those lyrics are part of
                // the download, not a disposable cache entry: no
                // HIT_TTL expiry (see readCache), no cap eviction
                // (see evictCacheOverflow). Misses never pin: a
                // download with no lyrics found must keep the
                // normal retry behavior.
                if (Downloads.isDownloaded(ctx, track)) o.put("pin", true)
                o.put("source", data.source)
                o.put("instrumental", data.instrumental)
                data.synced?.let { lines ->
                    val arr = JSONArray()
                    lines.forEach { arr.put(JSONObject().put("t", it.timeMs).put("x", it.text)) }
                    o.put("synced", arr)
                }
                val plain = JSONArray()
                data.plainLines.forEach { plain.put(it) }
                o.put("plain", plain)
            }
            // Atomic publish (0.6.13): fetch now also runs from
            // download completion, concurrently with the lyrics
            // screen — a bare writeText could interleave two
            // writers into unparseable JSON. Temp + rename.
            val dest = cacheFile(ctx, track)
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            evictCacheOverflow(ctx, keep = dest)
        } catch (_: Exception) {
            // Cache failure must never break lyrics display.
        }
    }

    /** Bounds the cache directory (0.6.13): one file per track
     *  ever fetched grew without limit. Oldest files beyond
     *  [MAX_CACHE_FILES] are evicted on write. 0.6.20: pinned
     *  entries (lyrics of downloaded tracks) are NEVER evicted —
     *  if pins alone exceed the cap, the cap loses; an entry
     *  whose JSON can't be read counts as unpinned. */
    private fun evictCacheOverflow(ctx: Context, keep: File) {
        try {
            val files = dir(ctx).listFiles() ?: return
            if (files.size <= MAX_CACHE_FILES) return
            files.filter { it != keep && !isPinned(it) }
                .sortedBy { it.lastModified() }
                .take(files.size - MAX_CACHE_FILES)
                .forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    /** The pin flag of a stored entry, read from its JSON. */
    private fun isPinned(f: File): Boolean =
        try {
            JSONObject(f.readText()).optBoolean("pin")
        } catch (_: Exception) {
            false
        }

    /** Drops one track's cache entry (0.6.20): called from the
     *  download-removal path, so a downloaded track's pinned
     *  lyrics leave with the download they rode in with. */
    fun dropEntry(ctx: Context, track: Track) {
        try {
            cacheFile(ctx, track).delete()
        } catch (_: Exception) {
        }
    }

    /** Fetches lyrics through the provider chain (cache first).
     *  Every step appends its outcome to the fetch's notes; the
     *  joined notes become [lastReport] either way, so a total
     *  failure still explains itself on screen. */
    fun fetch(ctx: Context, track: Track): LyricsData? {
        if (LinkMedia.isMarked(ctx, track)) {
            lastReport = "Lyrics are off for videos opened from a link"
            return null
        }
        readCache(ctx, track)?.let { cached ->
            lastReport = cached.report
                ?: if (cached.miss) "Providers had nothing when last asked (cached)"
                else "From the on-device lyrics cache"
            return cached.data
        }
        val notes = ArrayList<String>()
        val cleanTitle = normalizeTitle(track.title)
        val cleanArtist = normalizeArtist(track.artist)
        val clean = Track(
            track.id, cleanTitle, cleanArtist, track.duration,
            track.artworkSmall, track.artworkLarge, track.source, track.artistId
        )
        val changed = cleanTitle != track.title || cleanArtist != track.artist
        val result = lrclibGet(clean, notes)
            ?: lrclibSearch(cleanTitle, cleanArtist, track.duration, notes, "normalized")
            ?: lrclibSearch(track.title, null, track.duration, notes, "raw title")
            ?: ytmLyrics(track, notes)
            ?: neteaseLyrics(cleanTitle, cleanArtist, track.duration, notes)
            ?: qqLyrics(cleanTitle, cleanArtist, track.duration, notes)
            ?: kugouLyrics(cleanTitle, cleanArtist, track.duration, notes)
            ?: chartLyrics(cleanTitle, cleanArtist, notes)
            ?: lyricsOvh(cleanTitle, cleanArtist, notes)
            ?: if (changed) lyricsOvh(track.title, track.artist, notes) else null
        lastReport = notes.joinToString(" · ")
        // A miss only earns the long TTL when at least one
        // provider actually ANSWERED (an HTTP status came back).
        // If every attempt threw — offline, DNS, providers down —
        // the miss is a failure, cached for an hour, not a week.
        val anyResponse = notes.any {
            it.contains("HTTP ") || Regex(""": 200\b""").containsMatchIn(it)
        }
        writeCache(ctx, track, result, lastReport, failMiss = result == null && !anyResponse)
        return result
    }

    // ------------------------------------------------------------ metadata normalization

    private val bracketSegment = Regex("""\s*[\(\[][^\(\)\[\]]*[\)\]]""")
    private val featSegment = Regex("""\s+(feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)

    /** Title as LRCLIB knows it: bracketed/parenthesized segments
     *  removed ("(Official Video)", "[Official Audio]", "(Lyrics)",
     *  "(Visualizer)", "(Remastered)"), featuring credits cut,
     *  whitespace collapsed. A trailing "- Remaster" style dash tag
     *  is NOT cut: plenty of real titles contain dashes and LRCLIB
     *  indexes editions under their own names. */
    fun normalizeTitle(raw: String): String {
        var t = raw.replace(bracketSegment, " ")
        t = t.replace(featSegment, " ")
        return t.replace(Regex("""\s+"""), " ").trim().trim('-').trim()
    }

    /** Artist as LRCLIB knows it: YouTube's auto-generated channels
     *  append " - Topic"; bracketed segments go too. */
    fun normalizeArtist(raw: String): String {
        var a = raw.replace(bracketSegment, " ")
        a = a.replace(Regex("""\s+-\s+Topic\s*$""", RegexOption.IGNORE_CASE), " ")
        return a.replace(Regex("""\s+"""), " ").trim()
    }

    /** Comparison form for title similarity: lowercase alphanumerics
     *  and single spaces, nothing else. */
    private fun compareForm(s: String): String =
        s.lowercase().replace(Regex("""[^a-z0-9 ]"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    /** 0..100 similarity between two titles: exact 100, containment
     *  82, otherwise token overlap (Jaccard) scaled to 70. */
    private fun titleSimilarity(a: String, b: String): Int {
        val ca = compareForm(a)
        val cb = compareForm(b)
        if (ca.isEmpty() || cb.isEmpty()) return 0
        if (ca == cb) return 100
        if (ca.contains(cb) || cb.contains(ca)) return 82
        val ta = ca.split(' ').toSet()
        val tb = cb.split(' ').toSet()
        val union = ta.union(tb).size
        if (union == 0) return 0
        return (ta.intersect(tb).size * 70) / union
    }

    private fun shortOutcome(e: Exception): String {
        val msg = e.message?.replace('\n', ' ')?.trim().orEmpty()
        return e.javaClass.simpleName + if (msg.isEmpty()) "" else ": ${msg.take(60)}"
    }

    // ------------------------------------------------------------ providers

    private fun get(url: String, referer: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json")
            if (referer != null) setRequestProperty("Referer", referer)
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            // 0.6.13: capped read — the old readText() buffered
            // an unbounded response (search payloads are partly
            // attacker-influenceable via track metadata).
            // Overflow throws and counts as a provider failure.
            val text = stream?.bufferedReader()?.use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > 2 * 1024 * 1024) {
                        throw java.io.IOException("lyrics response too large")
                    }
                }
                sb.toString()
            } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Builds a result from one LRCLIB record, or null when it
     *  carries no usable lyrics. Instrumental records are returned
     *  flagged (they're a real answer, not a miss). */
    private fun fromLrclibRecord(o: JSONObject): LyricsData? {
        val syncedText = o.optString("syncedLyrics", "").takeIf { it.isNotBlank() }
        val plainText = o.optString("plainLyrics", "").takeIf { it.isNotBlank() }
        val instrumental = o.optBoolean("instrumental")
        if (syncedText == null && plainText == null) {
            return if (instrumental) {
                LyricsData(null, emptyList(), "LRCLIB", instrumental = true)
            } else null
        }
        val synced = syncedText?.let { parseLrc(it) }?.takeIf { it.isNotEmpty() }
        val plain = when {
            plainText != null -> plainText.lines().map { it.trimEnd() }
            synced != null -> synced.map { it.text }
            else -> emptyList()
        }
        return LyricsData(synced, plain, "LRCLIB", instrumental)
    }

    private fun lrclibGet(track: Track, notes: MutableList<String>): LyricsData? = try {
        val sb = StringBuilder("https://lrclib.net/api/get?track_name=")
        sb.append(enc(track.title)).append("&artist_name=").append(enc(track.artist))
        if (track.duration > 0) sb.append("&duration=").append(track.duration)
        // Deliberately no album_name: YouTube tracks routinely lack
        // album metadata, and an empty required param kills the match.
        val (code, text) = get(sb.toString())
        when {
            code == 200 -> {
                val data = fromLrclibRecord(JSONObject(text))
                notes += if (data != null) "LRCLIB get: 200" else "LRCLIB get: 200, record had no lyrics"
                data
            }
            else -> {
                notes += "LRCLIB get: HTTP $code"
                null
            }
        }
    } catch (e: Exception) {
        notes += "LRCLIB get: ${shortOutcome(e)}"
        null
    }

    /** Candidate picking with the title gate: a record must BE this
     *  song (similarity >= 45) before duration may steer the choice.
     *  YouTube durations differ from LRCLIB's by a few seconds, so
     *  duration is a preference, never an exact-match requirement. */
    private fun lrclibSearch(
        title: String,
        artist: String?,
        durationSec: Int,
        notes: MutableList<String>,
        tag: String
    ): LyricsData? {
        return try {
        val sb = StringBuilder("https://lrclib.net/api/search?track_name=")
        sb.append(enc(title))
        if (!artist.isNullOrEmpty()) sb.append("&artist_name=").append(enc(artist))
        val (code, text) = get(sb.toString())
        if (code != 200) {
            notes += "LRCLIB search ($tag): HTTP $code"
            null
        } else {
            val arr = JSONArray(text)
            var considered = 0
            var bestSim = 0
            var best: Pair<LyricsData, Double>? = null
            // v6 sync fix: among SYNCED candidates the winner is the
            // one whose duration is CLOSEST to the track's real
            // duration — a synced file for a different edit of the
            // song (radio edit, extended mix) drifts against the
            // audio no matter how good its title match is. The old
            // flat +5000 "has sync" bonus let a high-similarity but
            // wrong-duration candidate beat the right one.
            var bestSynced: LyricsData? = null
            var bestSyncedDiff = Double.MAX_VALUE
            var bestSyncedSim = -1
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val data = fromLrclibRecord(item) ?: continue
                val sim = titleSimilarity(title, item.optString("trackName", ""))
                if (sim > bestSim) bestSim = sim
                if (sim < 45) continue
                considered++
                val durDiff = if (durationSec > 0) {
                    kotlin.math.abs(item.optDouble("duration", 0.0) - durationSec)
                        .coerceAtMost(120.0)
                } else {
                    30.0
                }
                if (data.synced != null &&
                    (durDiff < bestSyncedDiff ||
                        (durDiff == bestSyncedDiff && sim > bestSyncedSim))
                ) {
                    bestSynced = data
                    bestSyncedDiff = durDiff
                    bestSyncedSim = sim
                }
                val score = sim * 100.0 - durDiff * 15.0 +
                    (if (data.synced != null) 5000.0 else 0.0)
                if (best == null || score > best!!.second) best = data to score
            }
            if (bestSynced != null) {
                notes += "LRCLIB search ($tag): 200, ${arr.length()} candidates, " +
                    "synced pick by closest duration (off by ${bestSyncedDiff.toInt()}s)"
                return bestSynced
            }
            if (best == null) {
                notes += "LRCLIB search ($tag): 200, ${arr.length()} candidates, " +
                    "best title match $bestSim%${if (considered == 0) " (rejected)" else ""}"
                null
            } else {
                notes += "LRCLIB search ($tag): 200, ${arr.length()} candidates, accepted"
                best!!.first
            }
        }
        } catch (e: Exception) {
            notes += "LRCLIB search ($tag): ${shortOutcome(e)}"
            null
        }
    }

    private fun ytmLyrics(track: Track, notes: MutableList<String>): LyricsData? = try {
        if (track.source != SOURCE_YOUTUBE) {
            notes += "YouTube Music: skipped (not a YouTube track)"
            null
        } else {
            val lines = YtmApi.lyricsLines(track.id)
            if (lines.isNullOrEmpty()) {
                notes += "YouTube Music: HTTP 200, no lyrics sheet for this track"
                null
            } else {
                notes += "YouTube Music: 200"
                LyricsData(null, lines, "YouTube Music")
            }
        }
    } catch (e: Exception) {
        notes += "YouTube Music: ${shortOutcome(e)}"
        null
    }

    private fun neteaseLyrics(
        title: String,
        artist: String,
        durationSec: Int,
        notes: MutableList<String>
    ): LyricsData? {
        return try {
            val q = enc(listOf(title, artist).filter { it.isNotBlank() }.joinToString(" "))
            val (code, text) = get(
                "https://music.163.com/api/search/get/web?csrf_token=&s=$q&type=1&offset=0&total=true&limit=10"
            )
            if (code != 200) {
                notes += "NetEase: HTTP $code"
                return null
            }
            val songs = JSONObject(text).optJSONObject("result")?.optJSONArray("songs")
            if (songs == null || songs.length() == 0) {
                notes += "NetEase: 200, no matches"
                return null
            }
            var bestId = -1L
            var bestDiff = Long.MAX_VALUE
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                if (titleSimilarity(title, s.optString("name", "")) < 45) continue
                val durMs = s.optLong("duration", 0L)
                val diff = if (durationSec > 0 && durMs > 0) {
                    kotlin.math.abs(durMs / 1000 - durationSec)
                } else {
                    30L
                }
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestId = s.optLong("id", -1L)
                }
            }
            if (bestId <= 0L) {
                notes += "NetEase: 200, ${songs.length()} matches, none close enough"
                return null
            }
            val (lcode, ltext) = get(
                "https://music.163.com/api/song/lyric?os=pc&id=$bestId&lv=-1&kv=-1&tv=-1"
            )
            if (lcode != 200) {
                notes += "NetEase lyric: HTTP $lcode"
                return null
            }
            val lrc = JSONObject(ltext).optJSONObject("lrc")
                ?.optString("lyric", "")?.takeIf { it.isNotBlank() }
            if (lrc == null) {
                notes += "NetEase lyric: 200, empty"
                return null
            }
            val synced = parseLrc(lrc).takeIf { it.isNotEmpty() }
            val tagLine = Regex("^\\[[a-zA-Z#]+:.*\\]$")
            val plain = if (synced != null) {
                synced.map { it.text }
            } else {
                lrc.lines().map { it.trim() }
                    .filter { it.isNotEmpty() && !tagLine.matches(it) }
            }
            if (plain.isEmpty()) {
                notes += "NetEase lyric: 200, unparsable"
                return null
            }
            notes += "NetEase: 200"
            LyricsData(synced, plain, "NetEase")
        } catch (e: Exception) {
            notes += "NetEase: ${shortOutcome(e)}"
            null
        }
    }

    private fun fromLrcText(lrc: String, source: String): LyricsData? {
        val synced = parseLrc(lrc).takeIf { it.isNotEmpty() }
        val tagLine = Regex("^\\[[a-zA-Z#]+:.*\\]$")
        val plain = if (synced != null) {
            synced.map { it.text }
        } else {
            lrc.lines().map { it.trim() }
                .filter { it.isNotEmpty() && !tagLine.matches(it) }
        }
        if (plain.isEmpty()) return null
        return LyricsData(synced, plain, source)
    }

    private fun qqLyrics(
        title: String,
        artist: String,
        durationSec: Int,
        notes: MutableList<String>
    ): LyricsData? {
        return try {
            val q = enc(listOf(title, artist).filter { it.isNotBlank() }.joinToString(" "))
            val (code, text) = get(
                "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$q&format=json&n=5",
                referer = "https://y.qq.com"
            )
            if (code != 200) {
                notes += "QQ Music: HTTP $code"
                return null
            }
            val list = JSONObject(text).optJSONObject("data")?.optJSONObject("song")
                ?.optJSONArray("list")
            if (list == null || list.length() == 0) {
                notes += "QQ Music: 200, no matches"
                return null
            }
            var bestMid: String? = null
            var bestDiff = Long.MAX_VALUE
            for (i in 0 until list.length()) {
                val song = list.optJSONObject(i) ?: continue
                if (titleSimilarity(title, song.optString("songname", "")) < 45) continue
                val interval = song.optLong("interval", 0L)
                val diff = if (durationSec > 0 && interval > 0) {
                    kotlin.math.abs(interval - durationSec)
                } else {
                    30L
                }
                if (diff < bestDiff) {
                    bestDiff = diff
                    bestMid = song.optString("songmid", "").takeIf { it.isNotEmpty() }
                }
            }
            if (bestMid == null) {
                notes += "QQ Music: 200, ${list.length()} matches, none close enough"
                return null
            }
            val (lcode, ltext) = get(
                "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
                    "?songmid=${enc(bestMid)}&format=json&nobase64=1&g_tk=5381",
                referer = "https://y.qq.com/portal/player.html"
            )
            if (lcode != 200) {
                notes += "QQ Music lyric: HTTP $lcode"
                return null
            }
            val lrc = JSONObject(ltext).optString("lyric", "").takeIf { it.isNotBlank() }
            val data = lrc?.let { fromLrcText(it, "QQ Music") }
            notes += if (data != null) "QQ Music: 200" else "QQ Music lyric: 200, empty"
            data
        } catch (e: Exception) {
            notes += "QQ Music: ${shortOutcome(e)}"
            null
        }
    }

    private fun kugouLyrics(
        title: String,
        artist: String,
        durationSec: Int,
        notes: MutableList<String>
    ): LyricsData? {
        return try {
            val q = enc(title)
            val durationMs = if (durationSec > 0) durationSec * 1000 else 0
            val (code, text) = get(
                "https://lyrics.kugou.com/search?ver=1&man=yes&client=mobi" +
                    "&keyword=$q&duration=$durationMs"
            )
            if (code != 200) {
                notes += "Kugou: HTTP $code"
                return null
            }
            val candidates = JSONObject(text).optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                notes += "Kugou: 200, no matches"
                return null
            }
            var best: JSONObject? = null
            var bestDiff = Long.MAX_VALUE
            for (i in 0 until candidates.length()) {
                val cand = candidates.optJSONObject(i) ?: continue
                if (titleSimilarity(title, cand.optString("song", "")) < 45) continue
                val candMs = cand.optLong("duration", 0L)
                val diff = if (durationMs > 0 && candMs > 0) {
                    kotlin.math.abs(candMs - durationMs) / 1000
                } else {
                    30L
                }
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = cand
                }
            }
            if (best == null) {
                notes += "Kugou: 200, ${candidates.length()} matches, none close enough"
                return null
            }
            val (dcode, dtext) = get(
                "https://lyrics.kugou.com/download?ver=1&client=pc" +
                    "&id=${enc(best.optString("id"))}" +
                    "&accesskey=${enc(best.optString("accesskey"))}" +
                    "&fmt=lrc&charset=utf8"
            )
            if (dcode != 200) {
                notes += "Kugou lyric: HTTP $dcode"
                return null
            }
            val content = JSONObject(dtext).optString("content", "")
            val lrc = try {
                String(
                    android.util.Base64.decode(content, android.util.Base64.DEFAULT),
                    Charsets.UTF_8
                )
            } catch (_: Exception) {
                ""
            }
            val data = lrc.takeIf { it.isNotBlank() }?.let { fromLrcText(it, "Kugou") }
            notes += if (data != null) "Kugou: 200" else "Kugou lyric: 200, empty"
            data
        } catch (e: Exception) {
            notes += "Kugou: ${shortOutcome(e)}"
            null
        }
    }

    private fun chartLyrics(
        title: String,
        artist: String,
        notes: MutableList<String>
    ): LyricsData? {
        return try {
            if (artist.isBlank()) {
                notes += "ChartLyrics: skipped (no artist)"
                return null
            }
            val (code, text) = get(
                "https://api.chartlyrics.com/apiv1.asmx/SearchLyric?artist=${enc(artist)}&song=${enc(title)}"
            )
            if (code != 200) {
                notes += "ChartLyrics: HTTP $code"
                return null
            }
            val ids = Regex("<LyricId>(\\d+)</LyricId>").findAll(text)
                .map { it.groupValues[1] }.toList()
            val sums = Regex("<LyricChecksum>([^<]+)</LyricChecksum>").findAll(text)
                .map { it.groupValues[1] }.toList()
            val songs = Regex("<Song>([^<]*)</Song>").findAll(text)
                .map { xmlUnescape(it.groupValues[1]) }.toList()
            var pick = -1
            for (i in ids.indices) {
                val song = songs.getOrNull(i) ?: continue
                if (titleSimilarity(title, song) < 45) continue
                pick = i
                break
            }
            val sum = if (pick >= 0) sums.getOrNull(pick) else null
            if (pick < 0 || sum == null) {
                notes += "ChartLyrics: 200, ${ids.size} matches, none close enough"
                return null
            }
            val (gcode, gtext) = get(
                "https://api.chartlyrics.com/apiv1.asmx/GetLyric?lyricId=${ids[pick]}&lyricCheckSum=${enc(sum)}"
            )
            if (gcode != 200) {
                notes += "ChartLyrics lyric: HTTP $gcode"
                return null
            }
            val rawLyric = Regex("<Lyric>([\\s\\S]*?)</Lyric>").find(gtext)
                ?.groupValues?.get(1)
            val lines = rawLyric?.let { xmlUnescape(it) }?.lines()
                ?.map { it.trimEnd() }?.filter { it.isNotBlank() }
            if (lines.isNullOrEmpty()) {
                notes += "ChartLyrics lyric: 200, empty"
                return null
            }
            notes += "ChartLyrics: 200"
            LyricsData(null, lines, "ChartLyrics")
        } catch (e: Exception) {
            notes += "ChartLyrics: ${shortOutcome(e)}"
            null
        }
    }

    private fun xmlUnescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&#39;", "'").replace("&amp;", "&")

    private fun lyricsOvh(title: String, artist: String, notes: MutableList<String>): LyricsData? = try {
        if (artist.isBlank()) {
            notes += "lyrics.ovh: skipped (no artist)"
            null
        } else {
            // Path segments, not a query string: the form
            // encoder's "+" for spaces is NOT decoded as a
            // space in a path, so multi-word artists/titles
            // 404'd here (0.6.13). Query-string uses of enc()
            // elsewhere are correct as they are.
            val url = "https://api.lyrics.ovh/v1/" +
                enc(artist).replace("+", "%20") + "/" + enc(title).replace("+", "%20")
            val (code, text) = get(url)
            if (code != 200) {
                notes += "lyrics.ovh: HTTP $code"
                null
            } else {
                val plain = JSONObject(text).optString("lyrics", "").takeIf { it.isNotBlank() }
                if (plain == null) {
                    notes += "lyrics.ovh: 200, empty body"
                    null
                } else {
                    LyricsData(null, plain.lines().map { l -> l.trimEnd() }, "lyrics.ovh")
                }
            }
        }
    } catch (e: Exception) {
        notes += "lyrics.ovh: ${shortOutcome(e)}"
        null
    }

    // ------------------------------------------------------------ LRC parsing

    private val lrcTag = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")

    /**
     * Parses LRC text into timed lines. A line may carry several
     * timestamps (repeats) — each becomes its own entry. Metadata
     * tags ([ti:], [ar:], [offset:]…) never match the numeric tag
     * pattern. Lines are sorted by time; empty-text entries are kept
     * (they mark instrumental gaps in real LRC files).
     */
    fun parseLrc(text: String): List<LyriTimber> {
        val out = ArrayList<LyriTimber>()
        for (raw in text.lineSequence()) {
            val tags = lrcTag.findAll(raw).toList()
            if (tags.isEmpty()) continue
            val lyric = raw.replace(lrcTag, "").trim()
            for (m in tags) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val fracRaw = m.groupValues[3]
                val fracMs = when (fracRaw.length) {
                    0 -> 0L
                    1 -> fracRaw.toLong() * 100
                    2 -> fracRaw.toLong() * 10
                    else -> fracRaw.take(3).toLong()
                }
                out.add(LyriTimber(min * 60_000 + sec * 1000 + fracMs, lyric))
            }
        }
        return out.sortedBy { it.timeMs }
    }
}
