package com.arzx.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local library stores for v5: playlists, favorites (Liked Songs),
 * play history / listening stats, and imported on-device files.
 *
 * Everything lives in one SharedPreferences file ("arzxsh_library")
 * as JSON, the same persistence style the rest of the app already
 * uses (recents, downloads index). All functions are cheap index
 * reads or small writes; call them from any thread, but prefer the
 * background executor for the bigger lists.
 */

private const val LIB_PREFS = "arzxsh_library"

fun trackToJson(t: Track): JSONObject = JSONObject().apply {
    put("id", t.id)
    put("title", t.title)
    put("artist", t.artist)
    put("duration", t.duration)
    put("source", t.source)
    put("artistId", t.artistId ?: JSONObject.NULL)
    put("artworkSmall", t.artworkSmall ?: JSONObject.NULL)
    put("artworkLarge", t.artworkLarge ?: JSONObject.NULL)
    put("album", t.album ?: JSONObject.NULL)
    put("albumId", t.albumId ?: JSONObject.NULL)
}

fun trackFromJson(o: JSONObject): Track? = try {
    Track(
        o.getString("id"), o.getString("title"), o.optString("artist", ""),
        o.optInt("duration"),
        o.optString("artworkSmall", null)?.takeIf { it.isNotEmpty() },
        o.optString("artworkLarge", null)?.takeIf { it.isNotEmpty() },
        o.optString("source", SOURCE_AUDIUS),
        o.optString("artistId", null)?.takeIf { it.isNotEmpty() },
        o.optString("album", null)?.takeIf { it.isNotEmpty() },
        o.optString("albumId", null)?.takeIf { it.isNotEmpty() }
    )
} catch (_: Exception) {
    null
}

fun trackKey(t: Track): String = "${t.source}_${t.id}"

// ------------------------------------------------------------ playlists

data class Playlist(
    val id: String,
    val name: String,
    val createdAt: Long,
    val tracks: List<Track>,
    val cover: String? = null,
)

object Playlists {
    private const val KEY = "playlists"

    /** Parsed-once in-memory cache (0.6.3, audit S2): [all] used to
     *  re-parse the ENTIRE playlists JSON on every call, and it is
     *  called from navigation fingerprints and playback paths.
     *  Writes replace the cache, so it can never go stale. */
    @Volatile
    private var cached: List<Playlist>? = null

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    fun all(ctx: Context): List<Playlist> {
        cached?.let { return it }
        val raw = prefs(ctx).getString(KEY, null) ?: return emptyList()
        // 0.6.13 audit fix: PER-ITEM parse. One malformed
        // playlist object used to fail the whole array; the
        // empty result was cached and the next write persisted
        // it — every playlist gone because of one bad row. Bad
        // items are skipped; a wholly unparseable blob is
        // returned uncached.
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val parsed = ArrayList<Playlist>(arr.length())
        for (i in 0 until arr.length()) {
            try {
                val o = arr.getJSONObject(i)
                val ta = o.optJSONArray("tracks") ?: JSONArray()
                parsed += Playlist(
                    o.getString("id"),
                    o.optString("name", "Playlist"),
                    o.optLong("createdAt"),
                    List(ta.length()) { j -> trackFromJson(ta.getJSONObject(j)) }
                        .filterNotNull(),
                    o.optString("cover", null)?.takeIf { it.isNotEmpty() },
                )
            } catch (_: Exception) {
                // Skip the bad playlist; the rest stand.
            }
        }
        cached = parsed
        return parsed
    }

    fun get(ctx: Context, id: String): Playlist? = all(ctx).firstOrNull { it.id == id }

    private fun write(ctx: Context, list: List<Playlist>) {
        cached = list
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("createdAt", p.createdAt)
                put("cover", p.cover ?: JSONObject.NULL)
                val ta = JSONArray()
                p.tracks.forEach { ta.put(trackToJson(it)) }
                put("tracks", ta)
            })
        }
        prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    // 0.6.13 audit fix: every read-modify-write mutator in
    // this file is @Synchronized. The header invites calls
    // "from any thread", and two concurrent updates used to
    // interleave read → map → write and silently lose one.
    @Synchronized
    private fun update(ctx: Context, id: String, change: (Playlist) -> Playlist) {
        write(ctx, all(ctx).map { if (it.id == id) change(it) else it })
    }

    @Synchronized
    fun create(ctx: Context, name: String): Playlist {
        val p = Playlist(
            id = "pl_" + System.currentTimeMillis().toString(36) +
                "_" + (0..9999).random().toString(36),
            name = name.trim().ifEmpty { "Untitled Playlist" },
            createdAt = System.currentTimeMillis(),
            tracks = emptyList()
        )
        write(ctx, all(ctx) + p)
        return p
    }

    @Synchronized
    fun rename(ctx: Context, id: String, name: String) {
        val n = name.trim()
        if (n.isEmpty()) return
        update(ctx, id) { it.copy(name = n) }
    }

    @Synchronized
    fun delete(ctx: Context, id: String) {
        PlaylistPins.remove(ctx, id)
        write(ctx, all(ctx).filter { it.id != id })
    }

    @Synchronized
    fun setCover(ctx: Context, id: String, cover: String?) {
        update(ctx, id) { it.copy(cover = cover?.takeIf { c -> c.isNotEmpty() }) }
    }

    /** Appends the track unless the playlist already holds it. */
    @Synchronized
    fun addTrack(ctx: Context, id: String, track: Track): Boolean {
        var added = false
        update(ctx, id) { p ->
            if (p.tracks.any { trackKey(it) == trackKey(track) }) {
                p
            } else {
                added = true
                p.copy(tracks = p.tracks + track)
            }
        }
        return added
    }

    @Synchronized
    fun removeTrackAt(ctx: Context, id: String, index: Int) {
        update(ctx, id) { p ->
            if (index in p.tracks.indices) {
                p.copy(tracks = p.tracks.filterIndexed { i, _ -> i != index })
            } else p
        }
    }

    /** Replaces the whole track list (0.6.19, Mix Smart
     *  Reorder + its Undo): the caller computes the new order;
     *  this is the only write. */
    @Synchronized
    fun setTracks(ctx: Context, id: String, tracks: List<Track>) {
        update(ctx, id) { it.copy(tracks = tracks) }
    }

    /** Moves the track at [from] to [to] (explicit reorder control). */
    @Synchronized
    fun replaceArtwork(ctx: Context, healed: Track) {
        val key = trackKey(healed)
        val current = all(ctx)
        if (current.none { p -> p.tracks.any { trackKey(it) == key } }) return
        write(ctx, current.map { p ->
            p.copy(tracks = p.tracks.map { t ->
                if (trackKey(t) == key) {
                    t.copy(
                        artworkSmall = healed.artworkSmall,
                        artworkLarge = healed.artworkLarge
                    )
                } else {
                    t
                }
            })
        })
    }

    @Synchronized
    fun moveTrack(ctx: Context, id: String, from: Int, to: Int) {
        update(ctx, id) { p ->
            if (from !in p.tracks.indices || to !in p.tracks.indices || from == to) {
                p
            } else {
                val m = p.tracks.toMutableList()
                val item = m.removeAt(from)
                m.add(to, item)
                p.copy(tracks = m)
            }
        }
    }

}

object PlaylistPins {
    private const val KEY = "pinned_playlists"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    fun ids(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isPinned(ctx: Context, id: String): Boolean = id in ids(ctx)

    fun toggle(ctx: Context, id: String): Boolean {
        val cur = ids(ctx)
        val next = if (id in cur) cur - id else cur + id
        write(ctx, next)
        return id in next
    }

    fun remove(ctx: Context, id: String) {
        val cur = ids(ctx)
        if (id in cur) write(ctx, cur - id)
    }

    private fun write(ctx: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }
}

// ------------------------------------------------------------ favorites

/**
 * Liked Songs store. v4.1 kept favorites as bare `fav_<id>` booleans
 * in the activity preferences — enough for a heart, not enough for a
 * list. This store keeps the full track. MainActivity bridges the
 * two: the heart reads both, toggling writes both, and a one-time
 * backfill (from recents / downloads / local files) rescues pre-v5
 * likes into this store.
 */
object Favorites {
    private const val KEY = "favorites"

    /** Parsed-once caches (0.6.3, audit S2): [contains] sits on the
     *  playback-UI path (every state change re-checked the heart by
     *  re-parsing the whole Liked list). The key set makes it O(1). */
    @Volatile
    private var cached: List<Track>? = null

    @Volatile
    private var cachedKeys: Set<String> = emptySet()

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    /** Most recently liked first. */
    fun liked(ctx: Context): List<Track> {
        cached?.let { return it }
        val raw = prefs(ctx).getString(KEY, null) ?: return emptyList()
        val parsed = try {
            val arr = JSONArray(raw)
            List(arr.length()) { trackFromJson(arr.getJSONObject(it)) }.filterNotNull()
        } catch (_: Exception) {
            emptyList()
        }
        cached = parsed
        cachedKeys = parsed.map { trackKey(it) }.toHashSet()
        return parsed
    }

    fun contains(ctx: Context, track: Track): Boolean {
        liked(ctx)
        return trackKey(track) in cachedKeys
    }

    private fun write(ctx: Context, list: List<Track>) {
        cached = list
        cachedKeys = list.map { trackKey(it) }.toHashSet()
        val arr = JSONArray()
        list.forEach { arr.put(trackToJson(it)) }
        prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    @Synchronized
    fun add(ctx: Context, track: Track) {
        val cur = liked(ctx).filter { trackKey(it) != trackKey(track) }
        write(ctx, listOf(track) + cur)
    }

    @Synchronized
    fun remove(ctx: Context, track: Track) {
        write(ctx, liked(ctx).filter { trackKey(it) != trackKey(track) })
    }

    @Synchronized
    fun replaceArtwork(ctx: Context, healed: Track) {
        val key = trackKey(healed)
        val current = liked(ctx)
        if (current.none { trackKey(it) == key }) return
        write(ctx, current.map { t ->
            if (trackKey(t) == key) {
                t.copy(
                    artworkSmall = healed.artworkSmall,
                    artworkLarge = healed.artworkLarge
                )
            } else {
                t
            }
        })
    }
}

// ------------------------------------------------------------ history & stats

/**
 * Play history: one event per play() call (replays included), plus a
 * listened-time total accumulated from real player position time.
 * The listened total is an APPROXIMATION built from 500ms ticker
 * samples while audio is actually playing, and the stats screen
 * labels it as such.
 */
object PlayHistory {
    private const val KEY_EVENTS = "history_events"
    private const val KEY_LISTENED = "listened_ms_total"
    private const val MAX_EVENTS = 300

    /** Parsed-once event cache (0.6.3, audit S2/S10): [record] used
     *  to parse all ≤300 events, re-serialize them and write the
     *  whole string back ON THE MAIN THREAD on every play(). Now
     *  the in-memory list updates synchronously (so stats reads are
     *  always current) and the serialization + prefs write run on
     *  this single order-preserving thread. */
    @Volatile
    private var cachedEvents: MutableList<Pair<Track, Long>>? = null

    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun record(ctx: Context, track: Track) {
        val events = events(ctx).toMutableList()
        events.add(0, track to System.currentTimeMillis())
        while (events.size > MAX_EVENTS) events.removeAt(events.size - 1)
        cachedEvents = events
        // Snapshot for the persist thread: the live list keeps
        // mutating with later plays, and this write must carry the
        // state as of THIS record (single thread = write order is
        // record order, so the last write always wins correctly).
        val snapshot = ArrayList(events)
        val appCtx = ctx.applicationContext
        persistExecutor.execute {
            val arr = JSONArray()
            snapshot.forEach { (t, ts) ->
                arr.put(JSONObject().apply {
                    put("track", trackToJson(t))
                    put("ts", ts)
                })
            }
            prefs(appCtx).edit().putString(KEY_EVENTS, arr.toString()).apply()
        }
    }

    /** Newest first. */
    fun events(ctx: Context): List<Pair<Track, Long>> {
        cachedEvents?.let { return it }
        val raw = prefs(ctx).getString(KEY_EVENTS, null) ?: return emptyList()
        val parsed = try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val t = trackFromJson(o.getJSONObject("track")) ?: return@List null
                t to o.optLong("ts")
            }.filterNotNull()
        } catch (_: Exception) {
            emptyList()
        }
        val mutable = parsed.toMutableList()
        cachedEvents = mutable
        return mutable
    }

    @Synchronized
    fun replaceArtwork(ctx: Context, healed: Track) {
        val key = trackKey(healed)
        val current = events(ctx)
        if (current.none { trackKey(it.first) == key }) return
        val updated = current.map { (t, ts) ->
            val next = if (trackKey(t) == key) {
                t.copy(
                    artworkSmall = healed.artworkSmall,
                    artworkLarge = healed.artworkLarge
                )
            } else {
                t
            }
            next to ts
        }.toMutableList()
        cachedEvents = updated
        val snapshot = ArrayList(updated)
        val appCtx = ctx.applicationContext
        persistExecutor.execute {
            val arr = JSONArray()
            snapshot.forEach { (t, ts) ->
                arr.put(JSONObject().apply {
                    put("track", trackToJson(t))
                    put("ts", ts)
                })
            }
            prefs(appCtx).edit().putString(KEY_EVENTS, arr.toString()).apply()
        }
    }

    fun totalPlays(ctx: Context): Int = events(ctx).size

    fun topTracks(ctx: Context, limit: Int = 10): List<Pair<Track, Int>> {
        val counts = LinkedHashMap<String, Pair<Track, Int>>()
        for ((t, _) in events(ctx)) {
            val k = trackKey(t)
            val cur = counts[k]
            counts[k] = t to ((cur?.second ?: 0) + 1)
        }
        return counts.values.sortedByDescending { it.second }.take(limit)
    }

    /** (artist name, plays, a track carrying an artistId when known). */
    fun topArtists(ctx: Context, limit: Int = 10): List<Triple<String, Int, Track?>> {
        val counts = LinkedHashMap<String, Int>()
        val rep = HashMap<String, Track>()
        for ((t, _) in events(ctx)) {
            val name = t.artist.trim()
            if (name.isEmpty()) continue
            counts[name] = (counts[name] ?: 0) + 1
            val cur = rep[name]
            if (cur == null || (cur.artistId == null && t.artistId != null)) rep[name] = t
        }
        return counts.entries.sortedByDescending { it.value }
            .take(limit)
            .map { Triple(it.key, it.value, rep[it.key]) }
    }

    fun addListened(ctx: Context, ms: Long) {
        if (ms <= 0) return
        val p = prefs(ctx)
        p.edit().putLong(KEY_LISTENED, p.getLong(KEY_LISTENED, 0L) + ms).apply()
    }

    fun listenedMs(ctx: Context): Long = prefs(ctx).getLong(KEY_LISTENED, 0L)

}

// ------------------------------------------------------------ local files

/**
 * Imported on-device files. A local track's id IS its content:// URI
 * string; playback goes through MediaPlayer's Uri data source, and
 * access survives restarts via the persisted read permission taken
 * at import time. The files themselves are never copied.
 */
object LocalTracks {
    private const val KEY = "local_tracks"

    /** Parsed-once cache (0.6.3, audit S2 pattern). */
    @Volatile
    private var cached: List<Track>? = null

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    fun all(ctx: Context): List<Track> {
        cached?.let { return it }
        val raw = prefs(ctx).getString(KEY, null) ?: return emptyList()
        val parsed = try {
            val arr = JSONArray(raw)
            List(arr.length()) { trackFromJson(arr.getJSONObject(it)) }.filterNotNull()
        } catch (_: Exception) {
            emptyList()
        }
        cached = parsed
        return parsed
    }

    private fun write(ctx: Context, list: List<Track>) {
        cached = list
        val arr = JSONArray()
        list.forEach { arr.put(trackToJson(it)) }
        prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    /** Adds newly imported tracks, skipping URIs already imported. */
    @Synchronized
    fun addAll(ctx: Context, tracks: List<Track>): Int {
        val cur = all(ctx)
        val known = cur.map { it.id }.toHashSet()
        val fresh = tracks.filter { it.id !in known }
        if (fresh.isNotEmpty()) write(ctx, cur + fresh)
        return fresh.size
    }

    @Synchronized
    fun remove(ctx: Context, track: Track) {
        write(ctx, all(ctx).filter { it.id != track.id })
    }
}

// ------------------------------------------------------------ lyrics sync offsets (v6)

/**
 * Per-track lyrics sync offsets — the real-world cure for "lyrics
 * aren't synced": LRCLIB's timing belongs to the exact release it
 * was submitted against, and a different edit of the same song can
 * sit a second or two off. The offset shifts the LRC timestamps for
 * BOTH the highlight and tap-to-seek, so what you tap is where you
 * land. A global default (Settings → Playback) applies to tracks
 * with no per-track value.
 *
 * Sign convention (one place, applied everywhere): the effective
 * line time is `lineTimeMs - offsetMs`. A POSITIVE offset therefore
 * makes lines trigger EARLIER (use it when lyrics lag behind the
 * singing); negative delays them.
 */
/**
 * Per-track listen progress (0.6.14): the furthest fraction of a
 * track the user actually reached, recorded from the playback
 * ticker (throttled) and at track changes — real local data
 * only, never estimated. Home's "Jump back in" rings read it;
 * a track with no record simply has no ring. Finished tracks
 * (≥97%) are dropped: there is nothing to resume. Capped like
 * the history store, persisted off the main thread.
 */
object ListenProgress {
    private const val KEY = "listen_progress_v1"
    private const val MAX_ENTRIES = 120

    @Volatile
    private var cached: LinkedHashMap<String, Float>? = null

    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    private fun load(ctx: Context): LinkedHashMap<String, Float> {
        cached?.let { return it }
        val map = LinkedHashMap<String, Float>()
        try {
            val raw = prefs(ctx).getString(KEY, null)
            if (raw != null) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    map[o.getString("k")] = o.getDouble("f").toFloat()
                }
            }
        } catch (_: Exception) {
            map.clear()
        }
        cached = map
        return map
    }

    /** Records the position reached in [track]. Sub-4-second
     *  grazes and unknown durations are not progress. */
    fun record(ctx: Context, track: Track, posMs: Long, durMs: Long) {
        if (durMs <= 0L || posMs < 4000L) return
        val frac = (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
        val key = trackKey(track)
        val map = load(ctx)
        val done = frac >= 0.97f
        val changed = if (done) {
            map.remove(key) != null
        } else {
            val prev = map[key] ?: 0f
            if (frac > prev) {
                map[key] = frac
                true
            } else {
                false
            }
        }
        if (!changed) return
        while (map.size > MAX_ENTRIES) {
            val eldest = map.keys.firstOrNull() ?: break
            map.remove(eldest)
        }
        val snapshot = LinkedHashMap(map)
        val appCtx = ctx.applicationContext
        persistExecutor.execute {
            try {
                val arr = JSONArray()
                snapshot.forEach { (k, f) ->
                    arr.put(JSONObject().put("k", k).put("f", f.toDouble()))
                }
                prefs(appCtx).edit().putString(KEY, arr.toString()).apply()
            } catch (_: Exception) {
                // Progress is decorative; a failed write must
                // never disturb playback.
            }
        }
    }

    /** Fraction of [track] previously reached, 0 when unknown. */
    fun fraction(ctx: Context, track: Track): Float =
        load(ctx)[trackKey(track)] ?: 0f
}

object LyricOffsets {
    private const val KEY_PREFIX = "lyric_offset:"
    private const val KEY_GLOBAL = "lyric_offset_global"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    /** Key form: the same Downloads.key(track) the lyrics cache uses. */
    fun keyFor(track: Track): String = "${track.source}_${track.id}"

    fun globalMs(ctx: Context): Long = prefs(ctx).getLong(KEY_GLOBAL, 0L)

    fun setGlobalMs(ctx: Context, ms: Long) {
        prefs(ctx).edit().putLong(KEY_GLOBAL, ms.coerceIn(-5000L, 5000L)).apply()
    }

    fun trackMs(ctx: Context, track: Track): Long? {
        val p = prefs(ctx)
        val k = KEY_PREFIX + keyFor(track)
        return if (p.contains(k)) p.getLong(k, 0L) else null
    }

    fun setTrackMs(ctx: Context, track: Track, ms: Long) {
        prefs(ctx).edit()
            .putLong(KEY_PREFIX + keyFor(track), ms.coerceIn(-5000L, 5000L)).apply()
    }

    fun clearTrack(ctx: Context, track: Track) {
        prefs(ctx).edit().remove(KEY_PREFIX + keyFor(track)).apply()
    }

    /** Effective offset for a track: its own value, else the global. */
    fun effectiveMs(ctx: Context, track: Track): Long =
        trackMs(ctx, track) ?: globalMs(ctx)
}


// ------------------------------------------------------------ sort prefs + link media

object SortPrefs {
    const val RECENT = "recent"
    const val ORDER = "order"
    const val TITLE = "title"
    const val ARTIST = "artist"
    const val DURATION = "duration"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    fun get(ctx: Context, key: String, fallback: String): String =
        prefs(ctx).getString("sort_" + key, null) ?: fallback

    fun set(ctx: Context, key: String, mode: String) {
        prefs(ctx).edit().putString("sort_" + key, mode).apply()
    }
}

fun sortTracksByMode(list: List<Track>, mode: String): List<Track> = when (mode) {
    SortPrefs.TITLE -> list.sortedWith(compareBy<Track> { it.title.lowercase() })
    SortPrefs.ARTIST -> list.sortedWith(
        compareBy<Track> { it.artist.lowercase() }
            .thenBy { it.title.lowercase() }
    )
    SortPrefs.DURATION -> list.sortedBy { it.duration }
    else -> list
}

object LinkMedia {
    private const val KEY = "link_media_ids"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(LIB_PREFS, Context.MODE_PRIVATE)

    fun mark(ctx: Context, videoId: String) {
        val cur = prefs(ctx).getStringSet(KEY, emptySet()) ?: emptySet()
        if (videoId in cur) return
        prefs(ctx).edit().putStringSet(KEY, HashSet(cur).apply { add(videoId) }).apply()
    }

    fun isMarked(ctx: Context, track: Track): Boolean {
        if (track.source != SOURCE_YOUTUBE) return false
        val cur = prefs(ctx).getStringSet(KEY, emptySet()) ?: return false
        return track.id in cur
    }
}
