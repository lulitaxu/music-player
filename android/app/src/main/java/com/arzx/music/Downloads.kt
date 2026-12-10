package com.arzx.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Offline download store: audio files in the app's private files dir
 * plus a small JSON index in SharedPreferences. Works for both sources —
 * Audius via its stream URL, YouTube via the shared on-device resolver
 * ([StreamResolver], the same chain playback uses). Downloaded files
 * are an in-app offline cache only; nothing is exported to shared
 * storage.
 * All functions do disk/network work: background thread only, except
 * [entries]/[localFile]/[isDownloaded] which are cheap index reads.
 */
object Downloads {
    data class Entry(val track: Track, val fileName: String, val addedAt: Long = 0L)

    /**
     * Vault state for a track that is NOT (yet) fully downloaded.
     * Downloaded-ness itself is derived from the file index — a
     * state row only exists for queued / downloading / paused /
     * failed tracks, so it can never claim "downloaded" falsely.
     */
    data class Status(val state: String, val progress: Int, val error: String?)

    const val ST_QUEUED = "queued"
    const val ST_DOWNLOADING = "downloading"
    const val ST_PAUSED = "paused"
    const val ST_FAILED = "failed"

    /** Thrown by [downloadSync] when the caller's stop flag fires. */
    class StoppedException : RuntimeException("stopped")

    /** Internal (0.6.11): the server did not honor byte ranges
     *  exactly as asked — the segmented transfer aborts with this
     *  and the caller falls back to the plain single stream. Never
     *  surfaces to the UI. */
    private class RangeUnsupportedException : RuntimeException("range unsupported")

    // ------------------------------------------------------------ download manager (0.6.3, WS-D Bug D)

    /**
     * Downloads run HERE, on a process-lifetime executor owned by
     * this store object — NEVER on an activity executor. 0.6.2 ran
     * transfers on MainActivity's shared executor, whose
     * shutdownNow() in onDestroy INTERRUPTED the transfer thread
     * mid-stream: the field failure was a toast reading
     * "Download failed: InterruptedIOException: Thread
     * interrupted", and the download died with the screen. This
     * executor is never shut down; activity death cannot touch a
     * transfer, and neither can a second instance's lifecycle.
     *
     * 0.6.11 speed: THREE transfers run in parallel (was: a
     * single thread, so a queue of tracks downloaded strictly
     * one by one and total time was the SUM of every track).
     * Three is the honest ceiling here: more parallel streams
     * mostly split the same phone bandwidth thinner and heat
     * the SoC, they do not add throughput. Parallel workers are
     * why the vault's state/index writes below are @Synchronized:
     * two transfers finishing in the same moment must never
     * read-modify-write the shared JSON over each other.
     */
    private val dlExecutor = Executors.newFixedThreadPool(3)

    /** How many transfers [dlExecutor] runs at once (0.6.11). */
    private const val MAX_PARALLEL = 3

    /** Keys with a transfer running or queued on [dlExecutor]. */
    private val activeKeys = HashSet<String>()

    /** Pending stop intents per key: "pause" / "remove". Polled by
     *  the transfer loop (the StoppedException path), exactly as
     *  the activity-side map was — it just lives at process level
     *  now, next to the transfers it controls. */
    private val stopModes = HashMap<String, String>()

    /**
     * UI event sink, registered by the live activity: (trackKey,
     * event) with event in "progress" / "done" / "paused" /
     * "removed" / "failed". Invoked from the download thread; the
     * activity hops to the UI thread itself. Null when no UI is
     * alive — the vault states remain the source of truth and the
     * Downloads screen renders them on next open.
     */
    @Volatile
    var uiListener: ((String, String) -> Unit)? = null

    private fun notifyUi(key: String, event: String) {
        try {
            uiListener?.invoke(key, event)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun isActive(track: Track): Boolean = activeKeys.contains(key(track))

    @Synchronized
    fun anyActive(): Boolean = activeKeys.isNotEmpty()

    /** Human failure text for the Downloads row. The raw exception
     *  NEVER reaches the UI (0.6.2 toasted it verbatim). */
    private fun humanError(t: Throwable): String {
        val msg = t.message ?: ""
        return when {
            msg.startsWith("HTTP ") -> "Server error ($msg) — try again later"
            msg.contains("stream resolution failed") ->
                "Couldn't resolve the stream — try again"
            t is java.net.UnknownHostException || t is java.net.ConnectException ||
                t is java.net.SocketTimeoutException || t is java.net.SocketException ->
                "Network error — check your connection and tap Retry"
            else -> "Download failed — tap Retry"
        }
    }

    /**
     * Starts (or queues) a download. All state writes, progress
     * and completion handling happen on [dlExecutor]; returns
     * immediately. Re-starting an already-active key is a no-op.
     */
    fun start(ctx: Context, track: Track, quality: String) {
        val appCtx = ctx.applicationContext
        val key = key(track)
        synchronized(this) {
            if (!activeKeys.add(key)) return
            stopModes.remove(key)
            setStatus(
                appCtx, track,
                if (activeKeys.size > MAX_PARALLEL) ST_QUEUED else ST_DOWNLOADING, 0
            )
        }
        notifyUi(key, "progress")
        dlExecutor.execute {
            var lastPct = 0
            var err: Throwable? = null
            var interrupted = false
            var stopped = false
            setStatus(appCtx, track, ST_DOWNLOADING, 0)
            notifyUi(key, "progress")
            try {
                downloadSync(
                    appCtx, track, quality,
                    shouldContinue = { synchronized(this) { !stopModes.containsKey(key) } },
                    onProgress = { pct ->
                        lastPct = pct
                        if (pct % 10 == 0) {
                            setStatus(appCtx, track, ST_DOWNLOADING, pct)
                            notifyUi(key, "progress")
                        }
                    }
                )
            } catch (e: StoppedException) {
                stopped = true
            } catch (e: InterruptedIOException) {
                interrupted = true
            } catch (e: InterruptedException) {
                interrupted = true
            } catch (t: Throwable) {
                // An interrupt surfacing in another wrapper still
                // means "interrupted", never "failed".
                if (t.cause is InterruptedIOException || t.cause is InterruptedException) {
                    interrupted = true
                } else {
                    err = t
                }
            }
            val mode: String?
            synchronized(this) {
                activeKeys.remove(key)
                mode = stopModes.remove(key)
            }
            when {
                stopped && mode == "pause" -> {
                    setStatus(appCtx, track, ST_PAUSED, lastPct)
                    notifyUi(key, "paused")
                }
                stopped -> {
                    clearStatus(appCtx, key)
                    notifyUi(key, "removed")
                }
                interrupted -> {
                    // Survival rule: an interruption is a PAUSE
                    // with its progress kept, resumable from the
                    // Downloads row — never a raw failure.
                    setStatus(appCtx, track, ST_PAUSED, lastPct)
                    notifyUi(key, "paused")
                }
                err != null -> {
                    setStatus(appCtx, track, ST_FAILED, lastPct, humanError(err))
                    notifyUi(key, "failed")
                }
                else -> notifyUi(key, "done")
            }
        }
    }

    /** Pause: an in-flight transfer stops at its next chunk check
     *  and lands as [ST_PAUSED]; an idle row is re-labeled now. */
    fun pause(ctx: Context, track: Track) {
        val key = key(track)
        val active = synchronized(this) {
            if (activeKeys.contains(key)) {
                stopModes[key] = "pause"
                true
            } else {
                false
            }
        }
        if (!active) {
            setStatus(ctx, track, ST_PAUSED, statusOf(ctx, track)?.progress ?: 0)
            notifyUi(key, "paused")
        }
    }

    /** Remove: an in-flight transfer aborts and its row is
     *  dropped on completion; an idle row is dropped now. */
    fun removePending(ctx: Context, track: Track) {
        val key = key(track)
        val active = synchronized(this) {
            if (activeKeys.contains(key)) {
                stopModes[key] = "remove"
                true
            } else {
                false
            }
        }
        if (!active) {
            clearStatus(ctx, key)
            notifyUi(key, "removed")
        }
    }

    /**
     * Startup survival (0.6.3): transfers left at queued /
     * downloading by a dead process RESUME automatically instead
     * of being stamped failed. (A user-paused row is a different
     * persisted state and is never auto-resumed.) Orphaned .part
     * files are cleaned first — a resumed transfer restarts from
     * zero, as the row copy already states.
     */
    fun resumeInterruptedAsync(ctx: Context, quality: String) {
        val appCtx = ctx.applicationContext
        dlExecutor.execute {
            // Orphan sweep (0.6.13 audit fixes): .part files AND
            // .segN segment files — but NEVER a file belonging
            // to a transfer running right now. This executor is
            // process-lifetime, so a call landing mid-transfer
            // used to unlink live temp files out from under the
            // writers; their completion then failed on a dead
            // inode. Active keys are matched by their sanitized
            // file-name prefix.
            val activePrefixes = synchronized(this@Downloads) {
                activeKeys.map { it.replace(Regex("[^A-Za-z0-9_-]"), "_") }
            }
            fun ownedByActive(name: String): Boolean {
                val base = name.removeSuffix(".part")
                    .replace(Regex("""\.seg\d+$"""), "")
                    .substringBeforeLast('.')
                return activePrefixes.any {
                    base == it || base.startsWith("$it-") || base.startsWith("$it.")
                }
            }
            dir(appCtx).listFiles()?.forEach { f ->
                val orphan = f.name.endsWith(".part") ||
                    Regex(""".*\.seg\d+$""").matches(f.name)
                if (orphan && !ownedByActive(f.name)) f.delete()
            }
            val tracks = statusTrackMap(appCtx)
            statusMap(appCtx).entries.toList().forEach { (k, s) ->
                if (s.state == ST_QUEUED || s.state == ST_DOWNLOADING) {
                    val t = tracks[k]
                    if (t != null) {
                        start(appCtx, t, quality)
                    } else {
                        // A resumable state with NO track metadata
                        // (corrupt state_tracks) can never resume
                        // and must not render as "downloading"
                        // forever — clear it (0.6.13).
                        clearStatus(appCtx, k)
                    }
                }
            }
        }
    }

    private const val PREFS = "arzxsh_downloads"

    @Volatile
    private var cache: List<Entry>? = null

    /** Bumped on every index write (0.6.3, audit S6): lets
     *  navigation fingerprints be O(1) instead of stat-ing every
     *  downloaded file on every tab switch / screen render. */
    @Volatile
    private var indexVersion = 0

    fun key(track: Track): String = "${track.source}_${track.id}"

    @Volatile
    private var dirCache: File? = null

    private fun dir(ctx: Context): File =
        dirCache ?: File(ctx.filesDir, "downloads").apply { mkdirs() }
            .also { dirCache = it }

    // @Synchronized (0.6.11): with parallel transfers, a
    // completion's read of the index must not interleave with
    // another completion's write, or an entry gets lost. The
    // sections are short JSON ops; contention is negligible.
    @Synchronized
    fun entries(ctx: Context): List<Entry> {
        cache?.let { return it }
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("items", null) ?: return emptyList()
        // 0.6.13 audit fix: entries parse PER ITEM. One malformed
        // entry (an older build's shape, a torn write) used to
        // fail the WHOLE array, the empty result was cached, and
        // the next completion's writeAll persisted that empty
        // list over the real index — every download orphaned by
        // one bad row. Now a bad item is skipped, and a wholly
        // unparseable blob is returned uncached so a later read
        // can still recover.
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val parsed = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            try {
                val o = arr.getJSONObject(i)
                // Audit 2026-11-11: never re-trust the persisted
                // fileName. The write path only ever generates
                // sanitized, hash-suffixed names; anything with a
                // separator or parent reference would escape the
                // downloads dir in localFile/remove/delete paths,
                // so such an entry is skipped like any bad row.
                val storedName = o.getString("fileName")
                if (storedName.isBlank() || storedName.contains('/') ||
                    storedName.contains('\\') || storedName.contains("..")
                ) {
                    continue
                }
                parsed += Entry(
                    Track(
                        o.getString("id"), o.getString("title"), o.getString("artist"),
                        o.optInt("duration"),
                        o.optString("artworkSmall", null)?.takeIf { it.isNotEmpty() },
                        o.optString("artworkLarge", null)?.takeIf { it.isNotEmpty() },
                        o.optString("source", SOURCE_AUDIUS),
                        o.optString("artistId", null)?.takeIf { it.isNotEmpty() },
                        o.optString("album", null)?.takeIf { it.isNotEmpty() },
                        o.optString("albumId", null)?.takeIf { it.isNotEmpty() }
                    ),
                    storedName,
                    entryAddedAt(ctx, o, storedName)
                )
            } catch (_: Exception) {
                // Skip the bad item; the rest of the index stands.
            }
        }
        cache = parsed
        return parsed
    }

    private fun entryAddedAt(ctx: Context, o: JSONObject, fileName: String): Long {
        val stored = o.optLong("addedAt", 0L)
        if (stored > 0) return stored
        return File(dir(ctx), fileName).lastModified()
    }

    fun localFile(ctx: Context, track: Track): File? {
        val entry = entries(ctx).firstOrNull { key(it.track) == key(track) } ?: return null
        val f = File(dir(ctx), entry.fileName)
        return f.takeIf { it.exists() && it.length() > 0 }
    }

    fun isDownloaded(ctx: Context, track: Track): Boolean = localFile(ctx, track) != null

    /** Downloaded track keys from the cached index — ZERO file
     *  stats (0.6.3, audit S6). List builders snapshot this once
     *  and test membership per row instead of running a linear
     *  scan + File.exists()/length() per row on the main thread.
     *  The index is the source of truth for row badges; files are
     *  verified lazily when actually played or downloaded. */
    fun downloadedKeys(ctx: Context): Set<String> =
        entries(ctx).mapTo(HashSet()) { key(it.track) }

    /** O(1) change fingerprint for navigation retention: entry
     *  count + a version that moves on every index write. */
    fun fingerprint(ctx: Context): Int = entries(ctx).size * 131 + indexVersion

    /** Total bytes the download store currently occupies on disk. */
    fun storageBytes(ctx: Context): Long =
        entries(ctx).sumOf { File(dir(ctx), it.fileName).length() }

    /** Deletes every downloaded file and clears the index. */
    fun removeAll(ctx: Context) {
        // 0.6.13 audit fix: transfers in flight get a "remove"
        // stop intent FIRST, so a completion landing after the
        // wipe lands in the removed branch instead of writing
        // its entry (and file) straight back into the index.
        val known = HashMap<String, Track>()
        statusTrackMap(ctx).forEach { (k, t) -> known[k] = t }
        entries(ctx).forEach { known[key(it.track)] = it.track }
        val active = synchronized(this) { activeKeys.toList() }
        active.forEach { k -> known[k]?.let { removePending(ctx, it) } }
        entries(ctx).forEach { e ->
            File(dir(ctx), e.fileName).delete()
            deleteSegSiblings(ctx, e.fileName)
        }
        dir(ctx).listFiles()?.forEach { f ->
            if (f.name.endsWith(".part") || Regex(""".*\.seg\d+$""").matches(f.name)) {
                f.delete()
            }
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("states").remove("state_tracks").apply()
        synchronized(this) {
            statusCache?.clear()
            statusTrackCache?.clear()
        }
        writeAll(ctx, emptyList())
    }

    /** Segment temp files of one download ("<file>.seg0" …). */
    private fun deleteSegSiblings(ctx: Context, fileName: String) {
        dir(ctx).listFiles()?.forEach { f ->
            if (f.name.startsWith("$fileName.seg")) f.delete()
        }
    }

    /**
     * Downloads the track's audio into the store. Throws on failure.
     * [onProgress] receives 0–100 when the server reports a length
     * (invoked sparsely, on percent steps). [shouldContinue] is
     * polled during the transfer; returning false aborts with
     * [StoppedException] and removes the partial file (a paused
     * download restarts from zero on resume — the state label says
     * "Paused", it never pretends a resume offset exists).
     * Local tracks are their own file already and cannot be
     * "downloaded" — asking throws, honestly.
     */
    fun downloadSync(
        ctx: Context,
        track: Track,
        quality: String = "normal",
        shouldContinue: () -> Boolean = { true },
        onProgress: (Int) -> Unit = {}
    ): Entry {
        var streamUa: String? = null
        // 0.6.11 speed: reuse the playback ladder's known-good
        // resolution when one exists (the track is playing, or
        // was resolved moments ago) instead of walking every
        // client context again — that walk was seconds of pure
        // waiting before a single byte moved. A cached URL that
        // turns out stale is evicted and resolved fresh ONCE,
        // in the retry below.
        var usedCache = false
        fun resolveFresh(): String {
            val resolved = StreamResolver.resolveYoutube(track.id, quality)
            // googlevideo binds the URL to the requesting client:
            // the download fetch must send the producing context's
            // UA, exactly like playback (v5 sent none at all).
            streamUa = resolved.userAgent
            val u = resolved.url
                ?: throw RuntimeException("stream resolution failed: ${resolved.report}")
            StreamResolver.rememberGood(track.id, quality, resolved)
            return u
        }
        var url = when (track.source) {
            SOURCE_YOUTUBE -> {
                val cached = StreamResolver.cachedGood(track.id, quality)
                if (cached?.url != null) {
                    streamUa = cached.userAgent
                    usedCache = true
                    cached.url
                } else {
                    resolveFresh()
                }
            }
            SOURCE_LOCAL -> throw RuntimeException("already on this device")
            // 0.6.13: the id is a URL PATH segment — encoded as
            // one, so a `/`, `?` or `#` in bad metadata cannot
            // rewrite the request.
            else -> "https://api.audius.co/v1/tracks/" +
                java.net.URLEncoder.encode(track.id, "UTF-8").replace("+", "%20") +
                "/stream?app_name=arzxsh"
        }
        val ext = url.substringBefore("?").substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("m4a", "mp3", "opus", "webm", "aac", "ogg") } ?: "m4a"
        // 0.6.13 audit fix: the sanitized key is LOSSY — two ids
        // differing only in stripped characters used to map to
        // the same file and overwrite each other. A short hash
        // of the raw key keeps names collision-free. (Files
        // downloaded before this keep their old names; only new
        // downloads use the hashed scheme.)
        val keyHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key(track).toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
        val fileName = key(track).replace(Regex("[^A-Za-z0-9_-]"), "_") +
            "-" + keyHash + "." + ext
        val tmp = File(dir(ctx), "$fileName.part")

        fun openConn(u: String, range: String?): HttpURLConnection =
            (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                streamUa?.let { setRequestProperty("User-Agent", it) }
                range?.let { setRequestProperty("Range", it) }
            }

        // The pre-0.6.11 transfer, kept as the universal fallback:
        // one stream, 256KB buffers both ways (was 64KB into an
        // unbuffered file stream — a syscall per chunk on flash).
        fun singleStream(u: String) {
            val conn = openConn(u, null)
            try {
                if (conn.responseCode !in 200..299) throw RuntimeException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    BufferedOutputStream(tmp.outputStream(), 256 * 1024).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var read = 0L
                        var lastPct = -1
                        while (true) {
                            if (!shouldContinue()) throw StoppedException()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            read += n
                            // 0.6.13: never write past the
                            // declared length — a stream offering
                            // MORE than it declared is aborted,
                            // not stored.
                            if (total > 0 && read > total) {
                                throw RuntimeException("download larger than declared")
                            }
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        // A connection that closes early yields
                        // a SHORT file: refuse it instead of
                        // indexing a truncated download as a
                        // complete one (0.6.13 HIGH).
                        if (total > 0 && read != total) {
                            throw RuntimeException("truncated download")
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }

        // Segmented transfer (0.6.11): the file fetched as 4 byte
        // ranges in parallel. Per-connection throttling is the
        // norm on the CDNs behind both sources — one connection
        // gets a capped rate no matter how fast the phone's link
        // is, four connections stack their caps. Any deviation
        // (non-206 answer, short segment, wrong assembled size)
        // aborts with RangeUnsupportedException and the caller
        // falls back to singleStream, so a server that dislikes
        // ranges costs one probe, never a failed download.
        fun segmented(u: String, total: Long) {
            val segments = 4
            val segLen = (total + segments - 1) / segments
            val segFiles = (0 until segments).map { File(dir(ctx), "$fileName.seg$it") }
            val downloaded = java.util.concurrent.atomic.AtomicLong(0)
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val latch = java.util.concurrent.CountDownLatch(segments)
            var lastAggPct = -1
            val pool = Executors.newFixedThreadPool(segments)
            try {
                for (i in 0 until segments) {
                    pool.execute {
                        try {
                            val start = i * segLen
                            val end = minOf(start + segLen, total) - 1
                            if (start <= end) {
                                val conn = openConn(u, "bytes=$start-$end")
                                try {
                                    if (conn.responseCode != 206) throw RangeUnsupportedException()
                                    conn.inputStream.use { input ->
                                        BufferedOutputStream(segFiles[i].outputStream(), 256 * 1024).use { out ->
                                            val buf = ByteArray(256 * 1024)
                                            var segRead = 0L
                                            val segExpected = end - start + 1
                                            while (true) {
                                                if (!shouldContinue()) throw StoppedException()
                                                if (failure.get() != null) throw RangeUnsupportedException()
                                                val n = input.read(buf)
                                                if (n < 0) break
                                                segRead += n
                                                // 0.6.13: a 206 that
                                                // streams PAST the
                                                // requested range is
                                                // aborted here, at
                                                // the read — not
                                                // after the excess
                                                // already hit disk.
                                                if (segRead > segExpected) {
                                                    throw RangeUnsupportedException()
                                                }
                                                out.write(buf, 0, n)
                                                val agg = downloaded.addAndGet(n.toLong())
                                                val pct = (agg * 100 / total).toInt().coerceIn(0, 99)
                                                synchronized(segFiles) {
                                                    if (pct != lastAggPct) {
                                                        lastAggPct = pct
                                                        onProgress(pct)
                                                    }
                                                }
                                            }
                                            if (segRead != end - start + 1) throw RangeUnsupportedException()
                                        }
                                    }
                                } finally {
                                    conn.disconnect()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await()
                failure.get()?.let { throw it }
                BufferedOutputStream(tmp.outputStream(), 256 * 1024).use { out ->
                    val buf = ByteArray(256 * 1024)
                    segFiles.forEach { f ->
                        if (!f.exists()) return@forEach
                        f.inputStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                if (tmp.length() != total) throw RangeUnsupportedException()
            } finally {
                pool.shutdownNow()
                segFiles.forEach { it.delete() }
            }
        }

        // One full attempt of [u] into [tmp]: probe the headers,
        // go segmented when ranges are on offer and the file is
        // big enough for it to matter (>= 2MB), else single
        // stream. [tmp] is removed on any failure.
        fun transfer(u: String) {
            try {
                val probe = openConn(u, null)
                val code: Int
                val total: Long
                val ranges: String?
                try {
                    code = probe.responseCode
                    total = probe.contentLengthLong
                    ranges = probe.getHeaderField("Accept-Ranges")
                } finally {
                    probe.disconnect()
                }
                if (code !in 200..299) throw RuntimeException("HTTP $code")
                if (total >= 2L * 1024 * 1024 && ranges?.contains("bytes", ignoreCase = true) == true) {
                    try {
                        segmented(u, total)
                        return
                    } catch (_: RangeUnsupportedException) {
                        // Fall through to the plain stream.
                    }
                }
                singleStream(u)
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }

        try {
            transfer(url)
        } catch (e: StoppedException) {
            throw e
        } catch (t: Throwable) {
            if (!usedCache) throw t
            // The cached URL was stale (googlevideo links expire):
            // evict it, resolve fresh, retry the transfer ONCE.
            // The extension/file name stay from the first URL —
            // same track, same quality, same format pick.
            StreamResolver.forgetGood(track.id, quality)
            usedCache = false
            url = resolveFresh()
            transfer(url)
        }
        if (tmp.length() == 0L) {
            tmp.delete()
            throw RuntimeException("empty download")
        }
        onProgress(100)
        val dest = File(dir(ctx), fileName)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        TagEmbed.embed(ctx, dest, track)
        if (!shouldContinue()) {
            dest.delete()
            throw StoppedException()
        }
        val entry = Entry(track, fileName, System.currentTimeMillis())
        // Atomic completion (0.6.11): with parallel transfers,
        // the read-modify-write of the index must not interleave
        // with another transfer completing in the same moment.
        synchronized(this) {
            writeAll(ctx, entries(ctx).filter { key(it.track) != key(track) } + entry)
            clearStatus(ctx, key(track))
        }
        return entry
    }

    @Synchronized
    fun replaceArtwork(ctx: Context, healed: Track) {
        val key = key(healed)
        val current = entries(ctx)
        if (current.none { key(it.track) == key }) return
        writeAll(ctx, current.map { e ->
            if (key(e.track) == key) {
                e.copy(
                    track = e.track.copy(
                        artworkSmall = healed.artworkSmall,
                        artworkLarge = healed.artworkLarge
                    )
                )
            } else {
                e
            }
        })
    }

    @Synchronized
    fun remove(ctx: Context, track: Track) {
        // 0.6.13: an in-flight transfer for this track gets its
        // "remove" intent FIRST — its completion then lands in
        // the removed branch instead of resurrecting the entry
        // the user just deleted. (Also covers a track with no
        // index entry yet, which the old body silently skipped.)
        removePending(ctx, track)
        // 0.6.20: the track's pinned lyrics entry leaves with
        // its download (see Lyrics.dropEntry).
        Lyrics.dropEntry(ctx, track)
        val all = entries(ctx)
        val entry = all.firstOrNull { key(it.track) == key(track) } ?: return
        File(dir(ctx), entry.fileName).delete()
        deleteSegSiblings(ctx, entry.fileName)
        clearStatus(ctx, key(track))
        writeAll(ctx, all.filter { key(it.track) != key(track) })
    }

    // ------------------------------------------------------------ vault states

    // 0.6.13 audit fix: the two vault maps live in MEMORY,
    // loaded once, and persistence serializes the in-memory
    // copy. setStatus runs on every progress tick (up to ~10
    // per download × 3 parallel); the old code re-PARSED both
    // full JSON blobs on every single call, inside the object
    // monitor, stalling completions behind prefs reads.
    @Volatile
    private var statusCache: LinkedHashMap<String, Status>? = null

    @Volatile
    private var statusTrackCache: HashMap<String, Track>? = null

    @Synchronized
    private fun statusMap(ctx: Context): LinkedHashMap<String, Status> {
        statusCache?.let { return it }
        val out = LinkedHashMap<String, Status>()
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("states", null)
        if (raw != null) {
            try {
                val o = JSONObject(raw)
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val s = o.getJSONObject(k)
                    out[k] = Status(
                        s.getString("state"),
                        s.optInt("progress"),
                        s.optString("error", null)?.takeIf { it.isNotEmpty() }
                    )
                }
            } catch (_: Exception) {
            }
        }
        statusCache = out
        return out
    }

    /** Track metadata for state rows, so the Downloads tab can
     *  render a failed/paused track without the file index. */
    @Synchronized
    private fun statusTrackMap(ctx: Context): MutableMap<String, Track> {
        statusTrackCache?.let { return it }
        val out = HashMap<String, Track>()
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("state_tracks", null)
        if (raw != null) {
            try {
                val o = JSONObject(raw)
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    trackFromJson(o.getJSONObject(k))?.let { out[k] = it }
                }
            } catch (_: Exception) {
            }
        }
        statusTrackCache = out
        return out
    }

    /** Serializes the in-memory maps. Callers hold the monitor
     *  (every entry point below is @Synchronized). */
    private fun persistStates(ctx: Context) {
        val map = statusCache ?: return
        val tracks = statusTrackCache ?: return
        val o = JSONObject()
        map.forEach { (k, s) ->
            o.put(k, JSONObject().apply {
                put("state", s.state)
                put("progress", s.progress)
                put("error", s.error ?: JSONObject.NULL)
            })
        }
        val to = JSONObject()
        tracks.forEach { (k, t) -> to.put(k, trackToJson(t)) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("states", o.toString())
            .putString("state_tracks", to.toString())
            .apply()
    }

    @Synchronized
    fun setStatus(ctx: Context, track: Track, state: String, progress: Int = 0, error: String? = null) {
        statusMap(ctx)[key(track)] = Status(state, progress, error)
        statusTrackMap(ctx)[key(track)] = track
        persistStates(ctx)
    }

    @Synchronized
    fun clearStatus(ctx: Context, key: String) {
        if (statusMap(ctx).remove(key) == null) return
        statusTrackMap(ctx).remove(key)
        persistStates(ctx)
    }

    /** Status for a track not in the downloaded index, else null. */
    @Synchronized
    fun statusOf(ctx: Context, track: Track): Status? =
        statusMap(ctx)[key(track)]

    /** All non-downloaded vault rows: (track, status), failed first. */
    @Synchronized
    fun pendingRows(ctx: Context): List<Pair<Track, Status>> {
        val tracks = statusTrackMap(ctx)
        val downloaded = entries(ctx).map { key(it.track) }.toHashSet()
        return statusMap(ctx).entries
            .filter { it.key !in downloaded }
            .mapNotNull { (k, s) -> tracks[k]?.let { it to s } }
            .sortedBy {
                when (it.second.state) {
                    ST_FAILED -> 0
                    ST_DOWNLOADING -> 1
                    ST_QUEUED -> 2
                    else -> 3
                }
            }
    }

    @Synchronized
    private fun writeAll(ctx: Context, list: List<Entry>) {
        cache = list
        indexVersion++
        val arr = JSONArray()
        list.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.track.id)
                put("title", e.track.title)
                put("artist", e.track.artist)
                put("duration", e.track.duration)
                put("source", e.track.source)
                put("artistId", e.track.artistId ?: JSONObject.NULL)
                put("artworkSmall", e.track.artworkSmall ?: JSONObject.NULL)
                put("artworkLarge", e.track.artworkLarge ?: JSONObject.NULL)
                put("album", e.track.album ?: JSONObject.NULL)
                put("albumId", e.track.albumId ?: JSONObject.NULL)
                put("fileName", e.fileName)
                put("addedAt", e.addedAt)
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("items", arr.toString()).apply()
    }
}
