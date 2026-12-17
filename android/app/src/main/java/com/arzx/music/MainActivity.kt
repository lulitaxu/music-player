package com.arzx.music

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.audiofx.AudioEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.ViewGroup
import android.animation.ValueAnimator
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import android.view.animation.AccelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.palette.graphics.Palette
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.asDrawable
import coil3.request.ImageRequest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

const val SOURCE_AUDIUS = "audius"
const val SOURCE_YOUTUBE = "youtube"
const val SOURCE_LOCAL = "local"
/** Sleep-timer fade ramp (0.6.8): the final 30 seconds of a
 *  timed sleep timer ramp the volume to zero — no hard cut. */
const val SLEEP_FADE_MS = 30_000L

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val duration: Int,
    val artworkSmall: String? = null,
    val artworkLarge: String? = null,
    /** Catalog this track came from: [SOURCE_AUDIUS] or [SOURCE_YOUTUBE]. */
    val source: String = SOURCE_AUDIUS,
    /** YouTube Music channel id of the track's artist, when known. */
    val artistId: String? = null,
    /** Album this track belongs to, when the source metadata
     *  carries it (0.6.15): YTM shelf rows name the album (and
     *  link it), album-page tracks are stamped with their page,
     *  local files carry their ID3 album tag. Null everywhere
     *  else — older persisted tracks simply have no album, and
     *  nothing invents one. [albumId] is the YTM browse id
     *  ("MPRE…") that opens the album page, when known. */
    val album: String? = null,
    val albumId: String? = null
)

/**
 * Artwork loader for the UI layer: downloads artwork on a background
 * pool, caches bitmaps, and guards against view recycling by tagging
 * each ImageView with the URL it is waiting for.
 *
 * v5.1 jank pass: bitmaps are decoded AT the size they will be shown
 * (two-pass sampled decode into size buckets), never at the source's
 * full resolution — YouTube's large thumbnails are 2268px squares,
 * and decoding those for a 52dp row was the artwork half of the
 * scroll/touch jank on the Helio G95. Cache keys carry the bucket,
 * so the same URL can live at row size and Now Playing size side by
 * side.
 *
 * 0.6.3 (audit S3): the bitmap cache is BYTE-sized now (it was a
 * 128-ENTRY count cache of ~1.1MB row bitmaps ≈ up to ~140MB of
 * heap — a prime suspect for whole-app GC heaviness). A URL-keyed
 * byte cache sits under every decode, so one network fetch feeds
 * ALL size buckets of an image (a track's art used to be downloaded
 * up to 5 times: row, mini, hero, blur, ambient — plus a 6th by
 * the playback service, which now reads through this loader too).
 * Hero/backdrop/ambient work runs on its own single thread so a
 * screenful of row decodes can never queue ahead of the player art.
 * Visible outside this file since 0.6.3 for [PlaybackService].
 */
object ArtworkLoader {
    /** ~28MB of decoded bitmaps, LRU by byte count. */
    private val cache = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** ~8MB of source bytes, one entry per URL, shared by every
     *  decode bucket of that URL. */
    private val bytesCache = object : LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    /** Row/list decodes. */
    private val pool = Executors.newFixedThreadPool(3)

    /** Hero art, blurred backdrops and ambient sampling: the
     *  player's surfaces never wait behind list rows. */
    private val heroPool = Executors.newSingleThreadExecutor()

    /** The app's internal files dir, anchored by MainActivity /
     *  PlaybackService on create (0.6.13 audit fix): file: artwork
     *  URLs are only ever honored under its local_art directory —
     *  a track whose metadata points at an arbitrary local path
     *  must not get that file read and rendered. */
    @Volatile
    var appFilesDir: java.io.File? = null

    @Volatile
    var appContext: android.content.Context? = null

    @Volatile
    var dataSaver: Boolean = false

    @Volatile
    private var coil: ImageLoader? = null

    /** Coil 3 loader (0.6.38): disk-cached artwork, the thing
     *  the hand-rolled loader never had. The OkHttp client
     *  carries the same SSRF guard downloadBytes enforces:
     *  https only, no private/loopback/link-local host on ANY
     *  hop (network interceptor runs per redirect), 8MB cap. */
    fun coilLoader(): ImageLoader? {
        coil?.let { return it }
        val ctx = appContext ?: return null
        val guard = Interceptor { chain ->
            val req = chain.request()
            if (req.url.scheme != "https") throw java.io.IOException("https only")
            val addrs = java.net.InetAddress.getAllByName(req.url.host)
            if (addrs.isEmpty() || addrs.any {
                    it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress
                }
            ) throw java.io.IOException("private host refused")
            val resp = chain.proceed(
                req.newBuilder().header("User-Agent", "arzxsh (Android)").build()
            )
            val len = resp.body?.contentLength() ?: -1L
            if (len > MAX_ART_BYTES) {
                resp.close()
                throw java.io.IOException("artwork too large")
            }
            resp
        }
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor(guard)
            .followSslRedirects(false)
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val loader = ImageLoader.Builder(ctx)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.15).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(ctx.cacheDir.resolve("artwork").toOkioPath())
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .build()
        coil = loader
        return loader
    }

    fun sized(url: String?, width: Int): String? {
        if (url == null) return null
        if (url.contains("googleusercontent.com")) {
            val wh = Regex("=w\\d+-h\\d+")
            if (wh.containsMatchIn(url)) return url.replace(wh, "=w$width-h$width")
            val sq = Regex("=s\\d+")
            if (sq.containsMatchIn(url)) return url.replace(sq, "=s$width")
            val wOnly = Regex("=w\\d+")
            if (wOnly.containsMatchIn(url)) return url.replace(wOnly, "=w$width-h$width")
            val hOnly = Regex("=h\\d+")
            if (hOnly.containsMatchIn(url)) return url.replace(hOnly, "=w$width-h$width")
            val q = url.indexOf('?')
            return if (q >= 0) {
                url.substring(0, q) + "=w$width-h$width" + url.substring(q)
            } else {
                "$url=w$width-h$width"
            }
        }
        if (url.contains("i.ytimg.com/vi/")) {
            val name = when {
                width > 640 -> "maxresdefault"
                width > 480 -> "sddefault"
                width > 320 -> "hqdefault"
                else -> "mqdefault"
            }
            return url.replace(Regex("/(default|mqdefault|hqdefault|sddefault|maxresdefault)\\.jpg"), "/$name.jpg")
        }
        val audius = Regex("/(150x150|480x480|1000x1000)(?=\\.)")
        if (audius.containsMatchIn(url)) {
            val seg = when {
                width > 480 -> "1000x1000"
                width > 150 -> "480x480"
                else -> "150x150"
            }
            return url.replace(audius, "/$seg")
        }
        return url
    }

    private fun fetchUrl(url: String?, bucket: Int): String? =
        if (dataSaver) url else sized(url, minOf(bucket, 1440))

    fun bestLarge(small: String?, large: String?, width: Int): String? {
        val square = listOf(large, small).firstOrNull {
            it != null && it.contains("googleusercontent.com")
        }
        return sized(square ?: large ?: small, width)
    }

    fun fallbackLarge(small: String?, large: String?, width: Int): String? {
        val primary = bestLarge(small, large, width)
        val other = listOf(large, small).firstOrNull { it != null && sized(it, width) != primary }
        return sized(other, width)
    }

    fun sourceBytes(url: String): ByteArray? = downloadBytes(url)

    /** In-flight decodes by "url@bucket" (0.6.13 audit fix):
     *  concurrent loads of the same image (row + mini + hero in
     *  one frame burst) used to each fetch and decode it; they
     *  now share the leader's single fetch/decode. */
    private val inFlight = HashMap<String, ArrayList<(Bitmap?) -> Unit>>()

    private fun decodeShared(
        url: String,
        bucket: Int,
        exec: java.util.concurrent.Executor,
        cb: (Bitmap?) -> Unit
    ) {
        val key = "$url@$bucket"
        synchronized(inFlight) {
            val waiters = inFlight[key]
            if (waiters != null) {
                waiters.add(cb)
                return
            }
            inFlight[key] = arrayListOf(cb)
        }
        exec.execute {
            val bmp = try {
                decode(url, bucket)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) cache.put(key, bmp)
            val cbs = synchronized(inFlight) { inFlight.remove(key) } ?: emptyList()
            cbs.forEach { it(bmp) }
        }
    }

    /** Bytes currently held by the in-memory artwork cache. */
    fun cacheBytes(): Long = cache.snapshot().values.sumOf { it.byteCount.toLong() }

    /** Drops every cached bitmap (Settings → Clear cache). */
    fun clearCache() {
        cache.evictAll()
        bytesCache.evictAll()
        coil?.memoryCache?.clear()
        coil?.diskCache?.clear()
    }

    /** Decode bucket (long-edge px) for a requested display size. */
    private fun bucketFor(targetPx: Int): Int = when {
        targetPx <= 128 -> 128
        targetPx <= 256 -> 256
        targetPx <= 512 -> 512
        targetPx <= 1024 -> 1024
        else -> 2048
    }

    fun load(url: String?, into: ImageView) = load(url, into, null)

    /**
     * Loads [url]; on failure tries [fallbackUrl] before giving up.
     * (v4 loaded exactly one URL: when the small YouTube thumbnail
     * failed, the mini player rendered an empty box even though the
     * large artwork was right there.)
     */
    fun load(url: String?, into: ImageView, fallbackUrl: String?) {
        val lp = into.layoutParams
        val target = if (lp != null && lp.width > 0) lp.width else 512
        load(url, into, fallbackUrl, target)
    }

    /** [targetPx] is the display size the caller knows (row height,
     *  mini player size, Now Playing width); decode size follows it. */
    fun load(url: String?, into: ImageView, fallbackUrl: String?, targetPx: Int) =
        load(url, into, fallbackUrl, targetPx, null)

    /** [onReady] fires on the UI thread only when this load's bitmap
     *  was actually applied to the view (never for a stale load a
     *  newer one superseded) — Now Playing uses it to fade the hero
     *  art in on track changes. */
    fun load(
        url: String?,
        into: ImageView,
        fallbackUrl: String?,
        targetPx: Int,
        onReady: (() -> Unit)?
    ) {
        if (url.isNullOrEmpty()) {
            if (!fallbackUrl.isNullOrEmpty() && fallbackUrl != url) {
                load(fallbackUrl, into, null, targetPx, onReady)
            } else {
                into.tag = null
                into.setImageDrawable(null)
            }
            return
        }
        val bucket = bucketFor(targetPx)
        val fetch = fetchUrl(url, bucket) ?: url
        val fetchFallback = fetchUrl(fallbackUrl, bucket)
        val key = "$fetch@$bucket"
        into.tag = key
        val hit = cache.get(key)
        if (hit != null) {
            into.setImageBitmap(hit)
            onReady?.invoke()
            return
        }
        into.setImageDrawable(null)
        // Hero-size work jumps the row queue (audit S3).
        val exec = if (bucket >= 1024) heroPool else pool
        // Delivery (0.6.13 audit fix): results land via the MAIN
        // handler — never on the decode thread — and only while
        // the view still wants THIS load (tag match). A view
        // that is not attached yet gets one chance on attach;
        // a recycled or re-purposed view never receives it.
        fun deliver(result: Bitmap?) {
            if (result == null) return
            Handler(Looper.getMainLooper()).post {
                if (into.tag != key) return@post
                if (into.isAttachedToWindow) {
                    into.setImageBitmap(result)
                    onReady?.invoke()
                } else {
                    into.addOnAttachStateChangeListener(
                        object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) {
                                v.removeOnAttachStateChangeListener(this)
                                if (v.tag == key) {
                                    into.setImageBitmap(result)
                                    onReady?.invoke()
                                }
                            }

                            override fun onViewDetachedFromWindow(v: View) {}
                        }
                    )
                }
            }
        }
        fun healFailed() {
            val ctx = appContext ?: return
            ArtworkHeal.maybeHeal(ctx, url) { healed ->
                Handler(Looper.getMainLooper()).post {
                    if (into.tag == key) {
                        val primary = if (targetPx > 512) {
                            healed.artworkLarge ?: healed.artworkSmall
                        } else {
                            healed.artworkSmall ?: healed.artworkLarge
                        }
                        val fallback = if (primary == healed.artworkSmall) {
                            healed.artworkLarge
                        } else {
                            healed.artworkSmall
                        }
                        load(primary, into, fallback, targetPx, onReady)
                    }
                }
            }
        }
        val loader = if (fetch.startsWith("https://")) coilLoader() else null
        if (loader != null) {
            val request = ImageRequest.Builder(into.context)
                .data(fetch)
                .size(bucket, bucket)
                .target(
                    onSuccess = { image ->
                        if (into.tag == key) {
                            val tooSmall = targetPx > 512 &&
                                maxOf(image.width, image.height) < targetPx * 3 / 5
                            if (tooSmall && !fetchFallback.isNullOrEmpty() &&
                                fetchFallback != fetch
                            ) {
                                load(fetchFallback, into, null, targetPx, onReady)
                            } else {
                                into.setImageDrawable(
                                    image.asDrawable(into.context.resources)
                                )
                                onReady?.invoke()
                            }
                        }
                    },
                    onError = {
                        if (into.tag == key) {
                            if (!fetchFallback.isNullOrEmpty() && fetchFallback != fetch) {
                                load(fetchFallback, into, null, targetPx, onReady)
                            } else {
                                healFailed()
                            }
                        }
                    }
                )
                .build()
            loader.enqueue(request)
            return
        }
        decodeShared(fetch, bucket, exec) { bmp ->
            val tooSmall = bmp != null && targetPx > 512 &&
                maxOf(bmp.width, bmp.height) < targetPx * 3 / 5
            if (bmp != null && !tooSmall) {
                deliver(bmp)
            } else if (!fetchFallback.isNullOrEmpty() && fetchFallback != fetch) {
                decodeShared(fetchFallback, bucket, exec) { fb ->
                    when {
                        fb != null && (bmp == null ||
                            maxOf(fb.width, fb.height) > maxOf(bmp.width, bmp.height)) ->
                            deliver(fb)
                        bmp != null -> deliver(bmp)
                        else -> healFailed()
                    }
                }
            } else if (bmp != null) {
                deliver(bmp)
            } else {
                healFailed()
            }
        }
    }

    /** Bitmap hand-off for non-view consumers (0.6.3): the
     *  playback service's notification art reads through the SAME
     *  caches instead of running its own private network fetch of
     *  an image the UI already downloaded (audit S3's 6th fetch).
     *  The callback fires on the main thread. */
    fun bitmapFor(url: String, maxPx: Int, onReady: (Bitmap?) -> Unit) {
        val bucket = bucketFor(maxPx)
        val fetch = fetchUrl(url, bucket) ?: url
        val key = "$fetch@$bucket"
        cache.get(key)?.let { bmp ->
            Handler(Looper.getMainLooper()).post { onReady(bmp) }
            return
        }
        decodeShared(fetch, bucket, heroPool) { bmp ->
            Handler(Looper.getMainLooper()).post { onReady(bmp) }
        }
    }

    /** Loads a heavily blurred, tiny version of the artwork for backdrops. */
    fun loadBlurred(url: String?, into: ImageView) {
        if (url.isNullOrEmpty()) {
            into.tag = null
            into.setImageDrawable(null)
            return
        }
        val key = "$url#blur"
        into.tag = key
        val hit = cache.get(key)
        if (hit != null) {
            into.setImageBitmap(hit)
            return
        }
        // 0.6.13 audit fix: the placeholder clears AT LOAD START.
        // A cache miss used to leave the PREVIOUS track's
        // backdrop on screen until the new blur landed — the
        // wrong artwork ghosting under the new track.
        into.setImageDrawable(null)
        // The blur output is 28px wide, but it is generated by
        // DOWNSCALING the caller's (high-resolution) URL — v5.1
        // passes the w1080 hero URL — never by upscaling a
        // thumbnail; a 256px decode keeps the gradients smooth.
        // 0.6.16: the decode runs on the shared pool, NOT the
        // single hero thread — queued behind the hero's own
        // full-size fetch/decode there, the backdrop landed
        // seconds after a track change (and read as "it only
        // updates when I touch the player"). The bytes are
        // already cached by the hero fetch, so this is a small
        // CPU decode that now proceeds in parallel.
        decodeShared(url, 256, pool) { small ->
            val blurred = small?.let { blur(it) }
            if (blurred != null) cache.put(key, blurred)
            Handler(Looper.getMainLooper()).post {
                if (into.tag == key) {
                    // A failed decode clears the view too (when
                    // it is still this load's view): no stale
                    // backdrop survives a track change.
                    if (blurred != null) into.setImageBitmap(blurred)
                    else into.setImageDrawable(null)
                }
            }
        }
    }

    /** Dominant vibrant color of [url]'s artwork for the ambient
     *  player glow, sampled from a 256px decode on the pool thread.
     *  The callback fires on the main thread; null means "no usable
     *  color" and the caller keeps the neutral background. One-shot
     *  per artwork — no per-frame work. */
    fun loadAmbientColor(url: String?, onColor: (Int?) -> Unit) {
        if (url.isNullOrEmpty()) {
            onColor(null)
            return
        }
        // 0.6.16: shared pool, not the single hero thread (see
        // loadBlurred) — the wash must land WITH the track
        // change, not seconds behind the hero decode.
        pool.execute {
            val bmp = decode(url, 256)
            val color = bmp?.let { dominantVibrant(it) }
            Handler(Looper.getMainLooper()).post { onColor(color) }
        }
    }

    /** Two-color palette of [url]'s artwork (0.6.14): the
     *  dominant vibrant hue plus a SECOND strong hue from the
     *  same image (or a hue-rotated sibling when the art is
     *  effectively monochrome). The lyrics page builds its
     *  whole backdrop from these two colors — no blurred photo
     *  anywhere. Callback on the main thread; null = no usable
     *  color. One-shot per artwork, same cost class as
     *  [loadAmbientColor]. */
    fun loadAmbientPalette(url: String?, onPalette: (Pair<Int, Int>?) -> Unit) {
        if (url.isNullOrEmpty()) {
            onPalette(null)
            return
        }
        pool.execute {
            val bmp = decode(url, 256)
            val palette = bmp?.let { paletteColors(it) }
            Handler(Looper.getMainLooper()).post { onPalette(palette) }
        }
    }

    /** Hue histogram shared by the ambient samplers: 36 buckets
     *  of saturation×value weight over saturated, mid-bright
     *  pixels (near-gray and near-black/white ignored). */
    private fun hueBuckets(bmp: Bitmap): FloatArray {
        val buckets = FloatArray(36)
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return buckets
        val hsv = FloatArray(3)
        var x = 0
        while (x < w) {
            var y = 0
            while (y < h) {
                Color.colorToHSV(bmp.getPixel(x, y), hsv)
                val s = hsv[1]
                val v = hsv[2]
                if (s >= 0.25f && v >= 0.12f && v <= 0.95f) {
                    val b = (hsv[0] / 10f).toInt().coerceIn(0, 35)
                    buckets[b] += s * v
                }
                y += 4
            }
            x += 4
        }
        return buckets
    }

    /** (primary, secondary) deep-saturated colors for the
     *  lyrics backdrop: primary is the winning hue (the same
     *  pick [dominantVibrant] makes, a touch brighter for the
     *  larger canvas), secondary the strongest hue at least
     *  ~50° away — the second color actually IN the artwork —
     *  or, for monochrome art, the primary's hue rotated 40°
     *  and deepened, so the gradient still has two voices. */
    private fun paletteColors(bmp: Bitmap): Pair<Int, Int>? {
        val palette = try {
            Palette.from(bmp).maximumColorCount(16).generate()
        } catch (_: Throwable) {
            return null
        }
        val primarySwatch = palette.vibrantSwatch ?: palette.dominantSwatch ?: return null
        val primary = deepened(primarySwatch.rgb, 0.66f, 0.50f)
        val secondSwatch = listOfNotNull(
            palette.lightVibrantSwatch, palette.darkVibrantSwatch,
            palette.mutedSwatch, palette.dominantSwatch
        ).firstOrNull { hueDistance(it.rgb, primarySwatch.rgb) >= 50f }
        val secondary = if (secondSwatch != null) {
            deepened(secondSwatch.rgb, 0.60f, 0.34f)
        } else {
            val hsv = FloatArray(3)
            Color.colorToHSV(primarySwatch.rgb, hsv)
            Color.HSVToColor(floatArrayOf(hsv[0] + 45f, 0.58f, 0.30f))
        }
        return primary to secondary
    }

    private fun hueDistance(a: Int, b: Int): Float {
        val ha = FloatArray(3); val hb = FloatArray(3)
        Color.colorToHSV(a, ha); Color.colorToHSV(b, hb)
        val d = kotlin.math.abs(ha[0] - hb[0]) % 360f
        return minOf(d, 360f - d)
    }

    private fun deepened(color: Int, sat: Float, value: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        return Color.HSVToColor(floatArrayOf(hsv[0], sat, value))
    }

    private fun dominantVibrant(bmp: Bitmap): Int? {
        if (bmp.width <= 0 || bmp.height <= 0) return null
        val palette = try {
            Palette.from(bmp).maximumColorCount(16).generate()
        } catch (_: Throwable) {
            return null
        }
        val swatch = palette.vibrantSwatch ?: palette.dominantSwatch ?: return null
        return deepened(swatch.rgb, 0.62f, 0.42f)
    }

    /** Hard cap on one artwork response (0.6.13): cover art is
     *  kilobytes; anything past ~8MB is not cover art, and the
     *  old unbounded readBytes() let it land in memory whole. */
    private const val MAX_ART_BYTES = 8 * 1024 * 1024

    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Fetch source bytes, serving repeat buckets of the same URL
     *  from the byte cache (0.6.3): one network fetch now feeds the
     *  row decode, the hero decode, the blur and the ambient sample
     *  of the same image. */
    private fun downloadBytes(url: String): ByteArray? {
        bytesCache.get(url)?.let { return it }
        val bytes = try {
            if (url.startsWith("file:")) {
                // Local artwork extracted at import time lives
                // ONLY in filesDir/local_art. The path is
                // canonicalized and confined there (0.6.13):
                // track metadata naming any other local file is
                // refused, never read.
                val base = appFilesDir?.let {
                    java.io.File(it, "local_art").canonicalFile
                } ?: return null
                val target = java.io.File(java.net.URI(url)).canonicalFile
                if (!target.path.startsWith(base.path + java.io.File.separator)) {
                    null
                } else {
                    java.io.FileInputStream(target).use { readCapped(it, MAX_ART_BYTES) }
                }
            } else if (url.startsWith("https://")) {
                // https only, and never a private / link-local /
                // loopback host (0.6.13): artwork URLs come from
                // remote metadata, and the loader must not become
                // a LAN probe on their say-so.
                // Audit 2026-11-11: redirects are followed MANUALLY
                // (instanceFollowRedirects=false) with the same
                // private-address check re-run on EVERY hop and on
                // EVERY resolved address (getAllByName): the old
                // code checked the original host once and let the
                // platform follow a 302 to a private target
                // unchecked. Residual: the check and the connect
                // still resolve DNS independently, so a rebinding
                // hostname with a sub-TTL flip remains a narrow
                // race; the blast radius is a blind, capped image
                // GET whose bytes only reach the image decoder.
                var current: URL? = URL(url)
                var hops = 0
                var fetched: ByteArray? = null
                while (current != null && hops <= 3) {
                    val hopUrl = current
                    current = null
                    val host = hopUrl.host
                    val addrs = if (host.isNullOrEmpty()) null else try {
                        java.net.InetAddress.getAllByName(host)
                    } catch (_: Exception) {
                        null
                    }
                    if (addrs.isNullOrEmpty() || addrs.any {
                            it.isLoopbackAddress || it.isLinkLocalAddress ||
                                it.isSiteLocalAddress
                        }
                    ) {
                        break
                    }
                    val conn = (hopUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = 10_000
                        instanceFollowRedirects = false
                        // Some artwork CDNs refuse the default Java user agent;
                        // identify the app like every other request it makes.
                        setRequestProperty("User-Agent", "arzxsh (Android)")
                    }
                    try {
                        val code = conn.responseCode
                        if (code in 200..299) {
                            fetched = conn.inputStream.use { readCapped(it, MAX_ART_BYTES) }
                        } else if (code in intArrayOf(301, 302, 303, 307, 308)) {
                            val loc = conn.getHeaderField("Location")
                            val next = if (loc.isNullOrEmpty()) null else
                                try { URL(hopUrl, loc) } catch (_: Exception) { null }
                            if (next != null && next.protocol == "https") {
                                current = next
                                hops++
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                fetched
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
        if (bytes != null) bytesCache.put(url, bytes)
        return bytes
    }

    /** Sampled decode: the result's dimensions land within
     *  [maxPx, 2×maxPx) on both axes instead of the source size. */
    private fun decode(url: String, maxPx: Int): Bitmap? {
        val bytes = downloadBytes(url) ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            // 0.6.13 audit fix: invalid bounds mean "not an
            // image we can size" — the old code fell back to a
            // FULL-SIZE decode of an arbitrary byte blob, the
            // OOM path on a 4GB-class device. Refuse instead.
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                // Sample from the LONGEST edge (the old loop
                // required BOTH axes to stay above the bucket,
                // so a wide banner decoded nearly full-size),
                // then keep total pixels bounded too.
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) {
                    sample *= 2
                }
                while (sample < 64 &&
                    (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > 4_500_000L
                ) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                try {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } catch (_: OutOfMemoryError) {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun blur(src: Bitmap): Bitmap {
        val w = 28
        val h = (src.height * (w.toFloat() / src.width)).toInt().coerceAtLeast(1)
        var bmp = Bitmap.createScaledBitmap(src, w, h, true)
        repeat(3) { bmp = boxBlur(bmp, 5) }
        // 0.6.3 (audit S9): the backdrop darkening is BAKED IN —
        // a per-row multiply from 0.72 (top) to 0.42 (bottom),
        // reproducing what Now Playing's color filter (110/255
        // flat) plus its separate full-screen shade gradient
        // used to composite at draw time on every frame. The
        // cached blur now IS the finished backdrop: the filter
        // and the shade layer are deleted, so the NP backdrop
        // stack renders one layer thinner. 28px wide; the cost
        // is noise, paid once per track.
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val f = if (h <= 1) 0.55f else 0.72f - 0.30f * (y.toFloat() / (h - 1))
            for (x in 0 until w) {
                val c = px[y * w + x]
                px[y * w + x] = Color.rgb(
                    (Color.red(c) * f).toInt(),
                    (Color.green(c) * f).toInt(),
                    (Color.blue(c) * f).toInt()
                )
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dx in -radius..radius) {
                    val xx = (x + dx).coerceIn(0, w - 1)
                    val c = px[y * w + xx]
                    r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
                }
                out[y * w + x] = Color.rgb(r / n, g / n, b / n)
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }
}

/**
 * One playback engine instance: a Media3 ExoPlayer plus the state
 * the activity's engine semantics need around it.
 *
 * Why ExoPlayer (v5.1): googlevideo stream URLs are bound to the
 * client context that requested them. ExoPlayer's HTTP data source
 * sends the SAME User-Agent as that context, per player instance;
 * MediaPlayer could not set one at all, and Stagefright's default
 * UA got resolved URLs rejected on device (what=-38). [retired]
 * replaces MediaPlayer's listener-detach trick: when a new track
 * starts, the outgoing instance is retired and every callback checks
 * it, so a stale completion or error can never fire into the new
 * track's session. All calls happen on the main thread (ExoPlayer's
 * contract) and are exception-shielded like the MediaPlayer code was.
 */
@UnstableApi
private class EnginePlayer(val exo: ExoPlayer) {
    @Volatile
    var retired = false

    @Volatile
    var readyFired = false

    var listener: Player.Listener? = null

    val isPlaying: Boolean
        get() = try { exo.isPlaying } catch (_: Exception) { false }

    /** Whether the player WANTS to play (0.6.19): at STATE_READY
     *  isPlaying can lag a frame behind playWhenReady, and the
     *  Mix solo-entrance decision reads both. */
    val playWhenReady: Boolean
        get() = try { exo.playWhenReady } catch (_: Exception) { false }

    val isEnded: Boolean
        get() = try { exo.playbackState == Player.STATE_ENDED } catch (_: Exception) { false }

    /** Duration in ms; negative (C.TIME_UNSET) until the player knows it. */
    val durationMs: Long
        get() = try { exo.duration } catch (_: Exception) { 0L }

    val positionMs: Long
        get() = try { exo.currentPosition } catch (_: Exception) { 0L }

    val audioSessionId: Int
        get() = try { exo.audioSessionId } catch (_: Exception) { 0 }

    fun setVolume(v: Float) {
        try { exo.volume = v.coerceIn(0f, 1f) } catch (_: Exception) {}
    }

    fun play() {
        try { exo.play() } catch (_: Exception) {}
    }

    fun pause() {
        try { exo.pause() } catch (_: Exception) {}
    }

    fun seekTo(ms: Long) {
        try { exo.seekTo(ms.coerceAtLeast(0L)) } catch (_: Exception) {}
    }

    fun release() {
        retired = true
        try { listener?.let { exo.removeListener(it) } } catch (_: Exception) {}
        try { exo.release() } catch (_: Exception) {}
    }
}

/**
 * Now Playing's ScrollView with drag-to-dismiss (0.6.1). A downward
 * drag that starts in the header/artwork zone WHILE the scroll is
 * at its very top is intercepted and handed to the activity, which
 * translates the whole Now Playing panel with the finger; every
 * other gesture scrolls exactly as a stock ScrollView. Taps are
 * never stolen: interception only happens on a MOVE that has
 * already passed the touch slop downward, so header buttons keep
 * their clicks (a stolen gesture just sends them CANCEL, like any
 * scroll). Velocity is tracked for the fling decision.
 */
private class NpScrollView(context: android.content.Context) : ScrollView(context) {
    /** Zone test, in this view's viewport coordinates: is [y] in
     *  the grabbable header/artwork band? Supplied by the activity
     *  from the real laid-out views. */
    var zoneTest: ((Float) -> Boolean)? = null
    /** Total downward displacement (px) while dragging. */
    var onDrag: ((Float) -> Unit)? = null
    /** Drag released: total displacement + Y velocity (px/s). */
    var onDragEnd: ((Float, Float) -> Unit)? = null

    private var downY = 0f
    private var dragging = false
    private var tracker: VelocityTracker? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = e.y
                dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain()
                tracker?.addMovement(e)
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(e)
                if (!dragging && scrollY == 0 && e.y - downY > slop &&
                    zoneTest?.invoke(downY) == true
                ) {
                    dragging = true
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker?.recycle()
                tracker = null
            }
        }
        return if (dragging) true else super.onInterceptTouchEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(e)
        tracker?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> onDrag?.invoke((e.y - downY).coerceAtLeast(0f))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dy = (e.y - downY).coerceAtLeast(0f)
                tracker?.computeCurrentVelocity(1000)
                val v = tracker?.yVelocity ?: 0f
                tracker?.recycle()
                tracker = null
                dragging = false
                onDragEnd?.invoke(dy, v)
            }
        }
        return true
    }
}

/**
 * Resume-progress ring for Home's "Jump back in" cards
 * (0.6.14): a thin track circle with a bright arc showing the
 * fraction of the track the user previously reached (real
 * data from [ListenProgress] — no record, no ring). Draw-only:
 * two arcs on one small canvas, no layout work, density read
 * per draw so it sizes identically on every screen.
 */
private class ProgressRingView(context: android.content.Context) : View(context) {
    var fraction: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        color = Color.argb(72, 255, 255, 255)
    }
    private val arcPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val rect = android.graphics.RectF()

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        if (fraction <= 0f || width <= 0 || height <= 0) return
        val stroke = 2.2f * resources.displayMetrics.density
        trackPaint.strokeWidth = stroke
        arcPaint.strokeWidth = stroke
        val inset = stroke / 2f + 1f
        rect.set(inset, inset, width - inset, height - inset)
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)
        canvas.drawArc(rect, -90f, 360f * fraction, false, arcPaint)
    }
}

@UnstableApi
class MainActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var pendingLinkId: String? = null

    /** Playback-only executor. v5 ran stream resolution on the shared
     *  [executor], where a single in-flight DOWNLOAD (minutes long)
     *  blocked every YouTube resolution queued behind it — a real
     *  chunk of the "playback starts slowly" complaint. Resolution,
     *  the retry ladder, radio and the Audius fallback live here;
     *  catalog/search/downloads stay on [executor]. */
    private val playerExecutor = Executors.newSingleThreadExecutor()

    /** Lyrics fetches run on their OWN executor: on the shared one
     *  a long download (minutes) starved the fetch and the overlay
     *  sat at "unavailable"; on the player executor a multi-request
     *  fetch could stall the playback ladder. Isolation both ways. */
    private val lyricsExecutor = Executors.newSingleThreadExecutor()

    /** Stats persistence (0.6.3, audit S10): recents/history JSON
     *  writes land here — single-threaded so write order is call
     *  order — instead of taxing play()'s main-thread prelude. */
    private val statsExecutor = Executors.newSingleThreadExecutor()

    /** Gapless warm/arm work (0.6.3, audit S5): pre-resolution
     *  walks live here, NOT on [playerExecutor], so a background
     *  warm-up can never sit FIFO-ahead of a user's tap-to-play on
     *  the foreground resolution ladder. */
    private val gaplessExecutor = Executors.newSingleThreadExecutor()

    /** Parallel fetch pool (0.6.3, audit S5): Search's five
     *  independent source calls run concurrently here instead of
     *  summing their round trips on the single-thread [executor]. */
    private val fetchPool = Executors.newFixedThreadPool(4)
    private val geminiExecutor = Executors.newSingleThreadExecutor()
    private val tracks = mutableListOf<Track>()
    private var player: EnginePlayer? = null
    private var current: Track? = null
    private var queue: List<Track> = emptyList()
    private var queueIndex: Int = -1
    private val recentTracks = mutableListOf<Track>()

    private lateinit var content: LinearLayout
    private lateinit var bottomBar: LinearLayout
    /** Mini player + its progress line, wrapped so the pair can
     *  collapse as one (0.6.15): with no track loaded the whole
     *  wrap is GONE — no empty slab, no dead transport buttons. */
    private lateinit var miniWrap: LinearLayout
    private lateinit var mini: LinearLayout
    private lateinit var visualizerView: LinearLayout
    private lateinit var miniArtwork: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlayButton: ImageView
    private lateinit var miniNextButton: ImageView

    private lateinit var nowPlaying: FrameLayout
    private lateinit var npArtwork: ImageView
    private lateinit var npTitle: TextView
    private lateinit var npArtist: TextView
    private lateinit var npSeek: SeekBar
    private lateinit var npElapsed: TextView
    private lateinit var npRemaining: TextView
    private lateinit var npPlayButton: ImageView
    private lateinit var npContextKindLabel: TextView
    private lateinit var npContextNameLabel: TextView
    private lateinit var npHeartBtn: ImageView
    private lateinit var npShuffleBtn: ImageView
    private lateinit var npRepeatBtn: ImageView
    private lateinit var npShuffleDot: View
    private lateinit var npRepeatDot: View
    private lateinit var npSleepBtn: ImageView

    // 0.6.9 morph state: ONE progress value (0 = collapsed at the
    // mini player, 1 = full Now Playing) drives the panel position,
    // the mini fade and the Now Playing content fade (applyNpMorph).
    private val npMorph = Springs.Value(0f)
    private var npMorphSpring: SpringAnimation? = null
    private var npMorphTarget = 0f

    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false
    private var generation = 0
    private var playToken = 0

    /** Process-ownership id (0.6.3, WS-D Bug A): claimed first
     *  thing in onCreate from [PlayerRegistry]. Every player this
     *  instance creates registers its release against it, and the
     *  async playback entry points refuse to run for a stale id —
     *  a dead instance can neither keep nor mint a player. */
    private var instanceId = 0

    /** This instance's bridge controls, identity-kept so a stale
     *  instance's onDestroy never unregisters a NEWER instance's
     *  controls from under it. */
    private var myControls: PlaybackBridge.Controls? = null

    /** A stop/pause intent that arrived while a tap-to-play was
     *  still resolving (0.6.3, WS-C), recorded as the token of
     *  the play it belongs to: EVERY start that play builds —
     *  the first build, a ladder retry, the Audius fallback's
     *  re-entry — lands prepared-and-paused instead of
     *  autoplaying against the user's explicit stop. A new
     *  play() supersedes it by advancing the token, so nothing
     *  clears it and no later build of the same play can lose
     *  it. -1 = no intent recorded. */
    @Volatile
    private var suppressPlayToken = -1

    /** Set by stopPlayback (0.6.3): while stopped, the bridge
     *  stays silent — refreshPlaybackUi must not re-push a paused
     *  snapshot and resurrect the notification the stop just
     *  ended. Cleared by the next real start. */
    @Volatile
    private var bridgeMuted = false
    private var activeTab = "Home"
    private var shuffleOn = false
    private var repeatMode = 0 // 0 = off, 1 = all, 2 = one
    private var playOrder: List<Int> = emptyList()
    private var smartBusy = false
    private val smartPickKeys = HashSet<String>()
    private var geminiSmartBusy = false
    private var smartPicks: List<Pair<Track, String>> = emptyList()
    private var smartPicksLoading = false
    private var smartPicksNote: String? = null
    private var smartPicksNoteAction: String? = null
    private var smartPicksForKey: String? = null
    private var smartPicksToken = 0
    private var lastGeminiAutoMs = 0L
    private var lastGeminiAutoSeedKey: String? = null
    private var queueItemsRef: MutableList<QueueItem>? = null
    private var queueTouchHelper: ItemTouchHelper? = null
    /** Built-in EQ (0.6.8): owns the audiofx effects riding the
     *  current player's audio session. Created in onCreate,
     *  synced from refreshPlaybackUi, released in onDestroy. */
    private lateinit var eqController: EqController
    private var sleepDeadline = 0L
    /** 0.6.8 sleep fade: true while the timed sleep timer is
     *  inside its final volume ramp (see beginSleepFade).
     *  Transition code (crossfade, gapless) reads it and stays
     *  out of the way — sleep wins over every transition. */
    private var sleepFadeRunning = false

    /** The sleep-expiry volume fade (0.6.13): a field, not a
     *  local, so onDestroy and every sleep-cancel path can
     *  removeCallbacks it — as an anonymous local it outlived
     *  both. */
    private var sleepFadeOut: Runnable? = null
    /** Length of the current timer's fade ramp: the last 30s,
     *  or the whole timer when a custom duration is shorter. */
    private var sleepFadeWindowMs = 0L

    private lateinit var npSleepLabel: TextView
    private lateinit var npError: TextView
    /** One-shot Now Playing notice (e.g. the Audius fallback line),
     *  shown when the next stream successfully prepares. */
    private var pendingNpNotice: String? = null
    private val manualIndices = mutableSetOf<Int>()
    private var sleepAfterTrack = false
    private var sleepAfterQueue = false
    private var artWasPlaying = false

    // ---- v5: crossfade (dual player) ----
    /** The outgoing player while a crossfade runs; null otherwise. */
    private var outPlayer: EnginePlayer? = null
    /** Track the CURRENT [player] instance is playing (for the
     *  repeat-one no-fade rule and crossfade bookkeeping). */
    private var activePlayerTrack: Track? = null
    private var fadeStep = 0
    private var fadeTotalSteps = 0
    private val crossfadeTick = object : Runnable {
        override fun run() {
            val out = outPlayer
            val cur = player
            val style = fadeStyle
            if (style == null) {
                // Legacy global-crossfade fade: EXACTLY the math
                // every release up to 0.6.18 shipped (linear swap).
                if (out == null || cur == null) return
                fadeStep++
                try {
                    val t = (fadeStep.toFloat() / fadeTotalSteps).coerceIn(0f, 1f)
                    out.setVolume(1f - t)
                    cur.setVolume(t)
                    if (fadeStep < fadeTotalSteps) {
                        handler.postDelayed(this, 100)
                    } else {
                        finishCrossfadeNow()
                    }
                } catch (_: Exception) {
                    finishCrossfadeNow()
                }
                return
            }
            // Styled Mix transition (0.6.19): the curves below are
            // what make Fade / Rise / Blend different sounds, not
            // different names — see beginStyledTransition.
            if (cur == null) {
                finishCrossfadeNow()
                return
            }
            fadeStep++
            try {
                val t = (fadeStep.toFloat() / fadeTotalSteps).coerceIn(0f, 1f)
                applyStyledCurve(style, t, out, cur)
                if (fadeStep < fadeTotalSteps) {
                    handler.postDelayed(this, 100)
                } else {
                    finishCrossfadeNow()
                }
            } catch (_: Exception) {
                finishCrossfadeNow()
            }
        }
    }

    /**
     * One step of a styled Mix transition at progress [t] (0..1).
     *
     *  - FADE: the textbook equal-power crossfade — outgoing
     *    cos(πt/2), incoming sin(πt/2); total power stays flat.
     *  - BLEND: the tracks genuinely play TOGETHER in the
     *    middle: the incoming completes its rise by 65% while
     *    the outgoing does not begin falling until 35% — both
     *    sit near full volume across the centre of the window.
     *  - RISE: equal-power out, a slower swelling in
     *    (sin^1.5), and the incoming's EQ sweeps open — its
     *    high bands start cut (a muffled, distant entrance)
     *    and open to the user's own EQ by the end, driven
     *    through [EqController]'s live override so nothing is
     *    persisted and the restore is the user's real settings.
     *
     * [out] is null on the solo path (a missed overlap window):
     * only the incoming side of the curve runs.
     */
    private fun applyStyledCurve(style: MixStyle, t: Float, out: EnginePlayer?, cur: EnginePlayer) {
        val halfPi = (Math.PI / 2).toFloat()
        when (style) {
            MixStyle.FADE -> {
                out?.setVolume(cos(t * halfPi))
                cur.setVolume(sin(t * halfPi))
            }
            MixStyle.BLEND -> {
                val inT = (t / 0.65f).coerceIn(0f, 1f)
                val outT = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f)
                out?.setVolume(cos(outT * halfPi))
                cur.setVolume(sin(inT * halfPi))
            }
            MixStyle.RISE -> {
                out?.setVolume(cos(t * halfPi))
                cur.setVolume(sin(t * halfPi).pow(1.5f))
                if (::eqController.isInitialized && eqController.overrideActive) {
                    // Smoothstep openness: slow at both ends of
                    // the sweep, like a filter knob turned by hand.
                    val open = t * t * (3f - 2f * t)
                    val bands = eqController.uiBandCount()
                    val closed = floatArrayOf(0.25f, 0f, -0.45f, -0.8f, -1f)
                    val fractions = FloatArray(bands) { band ->
                        val user = eqController.bandFraction(band)
                        val off = closed.getOrElse(band) { -0.6f }
                        (user + off * (1f - open)).coerceIn(-1f, 1f)
                    }
                    eqController.applyOverride(fractions)
                }
            }
        }
    }

    // ---- v5.1: YouTube retry ladder + crossfade source ----
    /** The player that was AUDIBLE when the current track was
     *  requested. Held across resolution (and across ladder attempts)
     *  so a crossfade can still start from the track the user is
     *  actually hearing; consumed by the next successful start. */
    private var fadeSource: EnginePlayer? = null
    /** Track the active YouTube ladder belongs to. */
    private var ytTrack: Track? = null
    /** Stage labels still to try, in order (see StreamResolver). */
    private var ytStageLabels: List<String> = emptyList()
    private var ytStage = -1
    /** Known-good cached resolution prepended as stage "CACHE". */
    private var ytCached: StreamResolver.Resolved? = null
    /** One report line per failed stage, printed if the ladder dies. */
    private val ytReports = mutableListOf<String>()
    private var ytQuality = "normal"

    // ---- v5.1: ticker change-guards (jank pass) ----
    /** iOS-style easing (cubic-bezier .32,.72,0,1) for Now Playing
     *  motion: real animator interpolation, never ticker steps. */
    private val iosEase = PathInterpolator(0.32f, 0.72f, 0f, 1f)

    /** Artwork key of the last track drawn into Now Playing, so the
     *  hero fade-in runs on track changes only. */
    private var lastNpArtKey: String? = null

    /** Transient visualizer bar sets (list rows); the mini player's
     *  set is registered permanently. One shared ValueAnimator
     *  pulses them all while playing. */
    private val visualizerBarSets = ArrayList<Array<View>>()

    /** Last decorative-pulse write (0.6.3): the ~30fps throttle. */
    private var lastPulseWriteMs = 0L
    private var miniVisualizerBars: Array<View>? = null
    private var visualizerAnimator: ValueAnimator? = null

    private var lastNpElapsed = ""
    private var lastNpRemaining = ""
    private var lastSleepLabel = ""

    // ---- v5: downloads vault glue ----
    // (0.6.3: the in-flight set + stop modes moved INTO the
    // Downloads store, next to the process-lifetime executor that
    // runs the transfers — see Downloads.start. What stays here
    // is purely view state:)
    /** Progress views of the visible Downloads rows, by track key. */
    private val dlProgressViews = mutableMapOf<String, Pair<ProgressBar, TextView>>()
    /** This instance's downloads UI listener, identity-kept so a
     *  stale instance's onDestroy never unregisters a newer
     *  instance's listener (same rule as myControls). */
    private var myDlListener: ((String, String) -> Unit)? = null

    /** This instance's Mix analysis listener (0.6.19),
     *  identity-kept like [myDlListener]. */
    private var myAnalysisListener: ((String) -> Unit)? = null

    // ---- v5: listening stats accumulation ----
    private var sessionListenedMs = 0L
    private var lastTickMs = 0L

    // ---- v5: lyrics overlay ----
    private lateinit var lyricsOverlay: FrameLayout
    private lateinit var lyricsScroll: ScrollView
    private lateinit var lyricsList: LinearLayout
    private lateinit var lyricsTitle: TextView
    private lateinit var lyricsArtist: TextView
    private lateinit var lyricsArt: ImageView
    private lateinit var lyricsStatus: TextView
    private var lyricsSyncedLines: List<LyriTimber> = emptyList()
    private var lyricsLineViews: List<TextView> = emptyList()
    private var lyricsActiveLine = -2
    /** Downloads.key() of the track the overlay currently shows. */
    private var lyricsKey: String? = null
    /** True while a lyrics fetch is in flight (double-tap guard). */
    private var lyricsLoading = false
    /** Track the lyrics overlay is showing (offset controls act on it). */
    private var lyricsTrack: Track? = null
    private lateinit var lyricsInsightBox: LinearLayout
    private var lyricsInsightKey: String? = null
    private var lyricsInsightToken = 0
    private var lyricsInsightLoading = false
    private lateinit var lyricsTranslitBtn: TextView
    private var lyricsPlainViews: List<TextView> = emptyList()
    private var lyricsOriginalLines: List<String> = emptyList()
    private var lyricsTranslitLines: List<String>? = null
    private var lyricsTranslitOn = false
    private var lyricsTranslitLoading = false
    private var lyricsTranslitToken = 0
    private var lyricsRetryTranslit = false
    /** The running lyrics auto-scroll animator (0.6.9): at most
     *  one exists; a user touch on the lyrics scroll cancels it
     *  so the highlight never fights the reader's finger. */
    private var lyricsScrollAnim: ValueAnimator? = null
    /** Branded loader shown centered while a lyrics fetch runs
     *  (0.6.14): the living logo, not a stock spinner. */
    private lateinit var lyricsLoader: EqLogoView
    /** Characters of the active line already swept bright
     *  (0.6.14 karaoke sweep): the ticker only rewrites the
     *  active line's spans when this count actually moves. */
    private var lyricsSweepChars = -1

    // ---- v6: Now Playing lyrics (above-title line + preview card) ----
    private lateinit var npLyricLine: TextView
    private lateinit var npLyricsCard: LinearLayout
    private var npLyrics: LyricsData? = null
    /** Downloads.key() of the track [npLyrics] belongs to. */
    private var npLyricsKey: String? = null
    private var npLyricIdx = -2
    private var lastNpLyricText: String? = null
    /** Running crossfades for the NP lyric swaps (0.6.14): one
     *  per surface, cancelled and replaced on the next swap so
     *  two fades never fight over the same view. */
    private var npLyricFadeLine: ValueAnimator? = null

    // ---- v6: "Playing from {context}" for the Now Playing top bar ----
    private var npContextKind = ""
    private var npContextName = ""

    /** Sets the Now Playing "Playing from" context (called by the
     *  screens that own a queue: playlist, album, artist, search…). */
    private fun setPlayContext(kind: String, name: String) {
        npContextKind = kind
        npContextName = name
        updateNpContext()
    }

    private fun updateNpContext() {
        if (!::npContextKindLabel.isInitialized) return
        val t = current
        val name = npContextName.ifEmpty { t?.artist ?: "" }
        npContextKindLabel.text =
            if (npContextKind.isEmpty()) "PLAYING FROM"
            else "PLAYING FROM " + npContextKind.uppercase()
        npContextNameLabel.text = name
    }

    // ---- v6: buffering state (mini player + Now Playing) ----
    /** True between a play() request and the player reaching READY
     *  (or BUFFERING in ExoPlayer terms). Drives the buffering
     *  indicators; cleared on ready/error/completion paths. */
    private var buffering = false
    private lateinit var miniProgress: ProgressBar
    private lateinit var npBuffering: ProgressBar
    private var lastMiniProgress = -1

    /** Last MediaSession position push (0.6.13): the ticker
     *  re-pushes the bridge position while playing, throttled
     *  to ~8s — it used to be written once at load time and
     *  went stale for the whole track. */
    private var lastPosPushMs = 0L

    // ---- v6: skeleton loading placeholders ----
    /** Placeholder blocks currently on screen, pulsed by ONE shared
     *  animator (alpha only — GPU-cheap on the Helio G95). Cleared
     *  whenever a screen rebuilds its content. */
    private val skeletonViews = ArrayList<View>()
    private var skeletonAnimator: ValueAnimator? = null

    // ---- v6: library screen state ----
    /** Active Library filter chip: all | playlists | liked |
     *  downloaded | saved | local. */
    private var libraryFilter = "all"
    /** Library layout: true = 3-column grid (inspo), false = rows. */
    private var libraryGrid = true

    // ---- v6 refinement: ambient player color ----
    /** Dominant vibrant color extracted from the current track's
     *  hi-res artwork (darkened for background use); null until the
     *  first extraction lands or when the artwork has no color. */
    private var ambientColor: Int? = null
    /** Downloads.key() of the track [ambientColor] belongs to. */
    private var ambientKey: String? = null
    /** Radial-glow layer inside Now Playing, above the blurred
     *  backdrop and below the content. */
    private lateinit var npAmbient: View
    private lateinit var npSheetDim: View
    /** Small in-memory cache: artwork URL -> ambient color. */
    private val ambientCache = HashMap<String, Int>()

    /** Two-color artwork palette for the current track
     *  (0.6.14): the lyrics page's backdrop is built from these
     *  colors alone. Null until extraction lands. */
    private var ambientPalette: Pair<Int, Int>? = null
    private val ambientPaletteCache = HashMap<String, Pair<Int, Int>>()

    private fun ambientOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Ambient color from artwork", true)

    /** Activity-result code for the local-file document picker. */
    private val reqImport = 4205
    private val reqProfilePhoto = 4206

    // Local profile (0.6.4, WS-2): every header avatar box ever
    // built by this instance (tab retention keeps more than one
    // alive), so a photo/name change refreshes all of them.
    // 0.6.13 audit fix: WEAK references — the list used to hold
    // every box ever built forever, and each profile change
    // re-decoded the photo into long-dead headers. Dead boxes
    // now drop out of the registry on their own; retained
    // roots keep theirs alive through the tree itself.
    private val avatarBoxes = ArrayList<WeakReference<FrameLayout>>()
    private var profilePreviewBox: FrameLayout? = null
    private var profileDialog: android.app.AlertDialog? = null

    /** Which full-screen section is showing (for live row refresh). */
    private var visibleScreen = "home"

    private lateinit var menuOverlay: FrameLayout
    private lateinit var menuPanel: LinearLayout
    private lateinit var menuTitle: TextView
    private lateinit var menuHeader: LinearLayout
    private lateinit var menuHeaderArt: ImageView
    private lateinit var menuHeaderTitle: TextView
    private lateinit var menuHeaderArtist: TextView
    private lateinit var menuHeaderContext: TextView
    private lateinit var menuList: LinearLayout
    private lateinit var menuScroll: ScrollView

    // ---- v6.1: content back-stack ----
    /** One entry per content (sub-)screen: a stable [key] (so a
     *  re-render of the same screen replaces, never duplicates) and
     *  a [restore] that re-renders the screen from scratch — the
     *  same way tab switches already rebuild screens here. The
     *  bottom entry is always the owning tab's root screen. */
    private class NavEntry(val key: String, val restore: () -> Unit)
    private val navStack = ArrayList<NavEntry>()
    /** True while a pop is re-rendering its target, so the target's
     *  own push/root-reset calls stay out of the way. */
    private var navRestoring = false

    // ---- v6.1: Now Playing drag-to-dismiss + pinned chrome ----
    /** The Now Playing ScrollView (drag-aware subclass). */
    private lateinit var npScroll: NpScrollView
    /** Pinned chevron-down: lives OUTSIDE the scroll content, so it
     *  is reachable no matter how far the player is scrolled. */
    private lateinit var npCloseBtn: ImageView

    // ---- visualizer (0.6.7: playback-driven, no audio capture) ----
    // The audiofx Visualizer is GONE: it needed RECORD_AUDIO, and a
    // microphone permission in a music player is exactly what Play
    // Protect flags. The bars are now animated from playback state
    // and position only (see setVisualizerPulsing): they move while
    // a track plays, freeze when it stalls, and stop when it stops.
    // No capture, no permission, nothing recorded — ever.

    // ---- v6.1: gapless playback (crossfade-off path) ----
    /** A fully-built second player for the definite next track,
     *  prepared (not playing) ahead of the boundary. [activated]
     *  flips when the boundary swap installs it as [player]; the
     *  prep listener behaves accordingly. [resolved] is kept so a
     *  player rejection after activation can still advance the
     *  YouTube ladder.
     *
     *  0.6.20: the prep now carries its own ladder state —
     *  [quality] and [pendingStages] are the YouTube stages not
     *  yet tried for this prep, [fromCache] marks a stream that
     *  came from the session's known-good cache. A player
     *  rejection BEFORE activation walks [pendingStages] and
     *  re-prepares instead of killing the prep outright (the
     *  0.6.19 behavior, which silently lost gapless whenever the
     *  one-shot resolution produced a stream the player refused). */
    private class GaplessPrep(
        val track: Track,
        val holder: EnginePlayer,
        val resolved: StreamResolver.Resolved?,
        val quality: String? = null,
        val pendingStages: List<String> = emptyList(),
        val fromCache: Boolean = false
    ) {
        @Volatile var ready = false
        @Volatile var activated = false
    }
    private var gaplessPrep: GaplessPrep? = null
    /** Track key the in-flight preload belongs to (double-arm guard). */
    private var gaplessArmingFor: String? = null
    /** One-shot boundary timer; fires the swap at duration − position. */
    private var gaplessFire: Runnable? = null

    // ---- 0.6.19: Mix (per-pair playlist transitions) ----
    /** The local playlist the current queue was started from, or
     *  null when playback has any other context. Set by the
     *  playlist page's play paths AFTER [setQueue] (which clears
     *  it — a fresh queue is a fresh context until its owner
     *  claims it). Mix transitions resolve against this playlist
     *  only, so a stored pair can never leak into an album, a
     *  search result or another playlist that happens to contain
     *  the same two tracks. */
    private var mixPlaylistId: String? = null

    /** A prepared incoming player for a custom Mix transition,
     *  built ahead of the overlap window like [GaplessPrep] but
     *  fired at the window's START (the outgoing keeps playing
     *  underneath as the crossfade's outgoing deck). Carries the
     *  same 0.6.20 ladder state as [GaplessPrep] — see its doc. */
    private class MixPrep(
        val pairKey: String,
        val track: Track,
        val holder: EnginePlayer,
        val resolved: StreamResolver.Resolved?,
        val quality: String? = null,
        val pendingStages: List<String> = emptyList(),
        val fromCache: Boolean = false
    ) {
        @Volatile var ready = false
        @Volatile var activated = false
    }
    private var mixPrep: MixPrep? = null
    /** Pair key the in-flight Mix preload belongs to. */
    private var mixArmingFor: String? = null

    /** The custom style the RUNNING fade belongs to (0.6.19), or
     *  null for a legacy global-crossfade fade (whose tick math
     *  is unchanged). A styled run with no outgoing deck
     *  (outPlayer == null) is a solo fade-in: the degraded path
     *  when a custom pair's overlap window was missed (slow
     *  resolve) and the boundary play() started the incoming
     *  alone — the style still shapes its entrance instead of a
     *  hard cut. */
    private var fadeStyle: MixStyle? = null
    /** Style chosen for the start currently being built by
     *  [startPlaybackInternal]; consumed by [onPlayerReady].
     *  Recomputed per ladder attempt, like the fade itself. */
    private var pendingFadeStyle: MixStyle? = null

    /** Playlist page state (0.6.19): which playlist is showing
     *  its Mix editor (null = Mix mode off), the pre-reorder
     *  track order kept for one-tap Undo, and the live BPM/key
     *  labels of the visible Mix rows by track key, so an
     *  analysis completing updates its row in place instead of
     *  rebuilding the screen. */
    private var mixModePlaylistId: String? = null
    private var mixUndo: Pair<String, List<Track>>? = null
    private val mixRowMeta = HashMap<String, Pair<TextView, TextView?>>()

    private lateinit var queueOverlay: FrameLayout
    private lateinit var queueRecycler: RecyclerView

    private val tabViews = mutableMapOf<String, Triple<LinearLayout, ImageView, TextView>>()
    /** Selected-tab dot indicators (0.6.15), keyed like [tabViews]. */
    private val tabDots = mutableMapOf<String, View>()
    private var tabPill: View? = null
    private var tabBarView: View? = null
    private val tabOrder = listOf("Home", "Search", "Library", "Downloads", "Settings")
    private var miniGlass: GlassBlurDrawable? = null
    private val categoryArtViews = mutableListOf<ImageView>()

    // ---- v6 Spotify palette (replaces the Apple-Music red era) ----
    // The accent is a THEME VARIABLE (Arz: "dont lock the color
    // fully"): Spotify green by default, changeable in Settings >
    // Appearance via preset swatches or a 0–360 hue slider. Every
    // accent use in the app reads this getter at view-build time,
    // and changing the theme rebuilds the shell + current screen,
    // so the new hue applies live, everywhere, with playback
    // untouched. [accentColor] is seeded from prefs in onCreate.
    private var accentColor: Int = Color.rgb(29, 185, 84) // Spotify green #1DB954
    private val accent: Int get() = accentColor
    private val errorColor = Color.rgb(243, 98, 110)

    /** Mixes the theme accent into [base] at [share] strength
     *  (0 = the base color, 1 = the accent itself), keeping the
     *  base's alpha. The math behind the 0.6.11 theme reach. */
    private fun tintWithAccent(base: Int, share: Float): Int {
        val a = accentColor
        return Color.argb(
            Color.alpha(base),
            (Color.red(base) * (1f - share) + Color.red(a) * share).toInt(),
            (Color.green(base) * (1f - share) + Color.green(a) * share).toInt(),
            (Color.blue(base) * (1f - share) + Color.blue(a) * share).toInt()
        )
    }

    // Theme reach (0.6.11, Arz: "there is theme color but it
    // doesn't change except button"): before this, the accent
    // only reached small controls — buttons, sliders, chips,
    // dots — while the app's big surfaces (page background,
    // cards, bars) stayed the same neutral grays for every
    // theme, so switching themes changed almost nothing you
    // could see. The base surfaces are now GETTERS that mix the
    // accent into the neutral at low strength: green gives a
    // deep green-black app, red a deep wine-black, blue a deep
    // navy-black. Still dark, still readable, but the whole app
    // wears the theme, not just its buttons. Every surface in
    // the app already reads these at build time, and a theme
    // change rebuilds shell + screen (applyAccent), so the new
    // atmosphere applies live everywhere at once.
    private val bgColor: Int get() = tintWithAccent(Color.rgb(18, 18, 18), 0.16f)
    private val surface: Int get() = tintWithAccent(Color.rgb(26, 26, 26), 0.12f)
    private val surface2: Int get() = tintWithAccent(Color.rgb(35, 35, 35), 0.14f)
    private val white50 = Color.rgb(167, 167, 167)
    private val white55 = Color.rgb(179, 179, 179) // #B3B3B3
    private val white75 = Color.argb(191, 255, 255, 255)
    private val placeholder: Int get() = surface2

    // ---- v6 fonts: Poppins (SIL Open Font License 1.1), the
    // closest free geometric sans to Spotify's proprietary Circular.
    // Loaded once from assets; every label() in the app flows
    // through these four faces.
    private val boldTf: Typeface by lazy {
        Typeface.createFromAsset(assets, "fonts/Poppins-Bold.ttf")
    }
    private val semiboldTf: Typeface by lazy {
        Typeface.createFromAsset(assets, "fonts/Poppins-SemiBold.ttf")
    }
    private val mediumTf: Typeface by lazy {
        Typeface.createFromAsset(assets, "fonts/Poppins-Medium.ttf")
    }
    private val regularTf: Typeface by lazy {
        Typeface.createFromAsset(assets, "fonts/Poppins-Regular.ttf")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val ticker = object : Runnable {
        override fun run() {
            // Loop discipline (0.6.3, audit S4): backgrounded AND
            // silent, the body sleeps — 0.6.2 ran the full pass
            // (progress writes, lyrics sync, gapless checks) ~2x
            // per second forever, screen off included. Playing in
            // the background still runs it: gapless arming and
            // listening accumulation are playback features, not
            // UI refresh. The 500ms cadence itself is kept so a
            // resume is instant.
            if (activityStopped && !isPlayingSafe()) {
                handler.postDelayed(this, 500)
                return
            }
            accumulateListening()
            updateProgress()
            updateLyricsHighlight()
            maybeArmMix()
            maybeArmGapless()
            maybeWarmAfterNext()
            handler.postDelayed(this, 500)
        }
    }

    /** True between onStop and onStart: the activity is not
     *  visible. Drives the ticker's sleep (see [ticker]). */
    @Volatile
    private var activityStopped = false

    /**
     * Listening-time accumulation for the stats screen: while audio
     * is really playing, add the elapsed wall time since the last
     * tick. Flush to the store in ~5s chunks (and at every play()
     * and on destroy) so the total survives process death.
     */
    private fun accumulateListening() {
        val now = System.currentTimeMillis()
        if (lastTickMs == 0L) {
            lastTickMs = now
            return
        }
        val delta = now - lastTickMs
        lastTickMs = now
        if (delta in 1..2000 && isPlayingSafe()) {
            sessionListenedMs += delta
            if (sessionListenedMs >= 5000) flushListened()
        }
    }

    private fun flushListened() {
        if (sessionListenedMs <= 0) return
        PlayHistory.addListened(this, sessionListenedMs)
        sessionListenedMs = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleLinkIntent(intent)
        // 0.6.3 (WS-D Bug A — the zombie player): before anything
        // else, take process ownership of playback. The claim
        // releases EVERY player a previous instance of this
        // activity left behind — its onDestroy is not guaranteed
        // to run before the process is reused, and the pre-0.6.3
        // teardown never released the fade-out source at all —
        // and the dead owner's bridge snapshot is dropped so the
        // service stops mirroring a ghost in the shade.
        instanceId = PlayerRegistry.claim()
        PlaybackBridge.clearState()
        ArtworkLoader.appFilesDir = filesDir
        ArtworkLoader.appContext = applicationContext
        ArtworkHeal.healedListener = { healed ->
            runOnUiThread {
                var changed = false
                for (i in recentTracks.indices) {
                    val t = recentTracks[i]
                    if (t.id == healed.id && t.source == healed.source) {
                        recentTracks[i] = t.copy(
                            artworkSmall = healed.artworkSmall,
                            artworkLarge = healed.artworkLarge
                        )
                        changed = true
                    }
                }
                if (changed) persistRecents()
            }
        }
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        eqController = EqController(this)
        recentTracks.addAll(loadRecents())
        // Last-good Innertube client memory persists on disk so the
        // stream resolver tries the working context first.
        YtmApi.initStore(this)
        // Downloads live at process level now (0.6.3, WS-D Bug
        // D): this instance just lends the manager its UI ears,
        // and anything a dead process left mid-transfer RESUMES
        // on the manager's own executor instead of being stamped
        // failed (the old reconcileOnStart behavior).
        val dlListener: (String, String) -> Unit = { key, event -> onDownloadEvent(key, event) }
        myDlListener = dlListener
        Downloads.uiListener = dlListener
        Downloads.resumeInterruptedAsync(this, effectiveDownloadQuality())
        // Mix analysis completions (0.6.19): the analyzer is a
        // process-level object like Downloads; this instance
        // lends it its UI ears the same way.
        val analysisListener: (String) -> Unit = { key -> onAnalysisDone(key) }
        myAnalysisListener = analysisListener
        TrackAnalyzer.listener = analysisListener
        backfillFavorites()
        loadAccentPref()
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        // Background playback (0.6.1): register the transport
        // controls the media notification + session call back into
        // — the very same functions the mini player uses. The
        // engine stays here in the activity; the service only
        // renders state (see PlaybackService).
        val controls = PlaybackBridge.Controls(
            toggle = { togglePlayback() },
            next = { playNext() },
            prev = { playPrevious() },
            seekTo = { ms -> player?.seekTo(ms) },
            stop = { stopPlayback() }
        )
        myControls = controls
        PlaybackBridge.controls = controls
        showShell()
        showHome()
        handler.post(ticker)
        // Quiet update check (0.6.3, WS-E): at most once a day,
        // and it only ever speaks when an update EXISTS.
        checkForUpdates(manual = false)
        // Update reminder (0.6.13): a pending update found by an
        // earlier check re-prompts on app start at most once
        // per 24h — no network needed, the record is on disk.
        maybeRemindPendingUpdate()
    }

    /**
     * One-time rescue of pre-v5 likes: v4.1 stored favorites as bare
     * `fav_<id>` booleans with no track metadata. Where the track
     * can be found again (recents, downloads, local files), lift it
     * into the Liked Songs store so it shows up in the list.
     */
    private fun backfillFavorites() {
        val prefs = getPreferences(MODE_PRIVATE)
        val legacyIds = prefs.all.keys
            .filter { it.startsWith("fav_") && prefs.getBoolean(it, false) }
            .map { it.removePrefix("fav_") }
        if (legacyIds.isEmpty()) return
        val pool = HashMap<String, Track>()
        recentTracks.forEach { pool[it.id] = it }
        Downloads.entries(this).forEach { pool[it.track.id] = it.track }
        LocalTracks.all(this).forEach { pool[it.id] = it }
        legacyIds.forEach { id ->
            pool[id]?.let { t -> if (!Favorites.contains(this, t)) Favorites.add(this, t) }
        }
    }

    /** The shell's root, kept so the overlay trees can attach to
     *  it lazily (0.6.3, audit S7). */
    private var shellRoot: FrameLayout? = null
    private var overlaysBuilt = false

    /** The shell's ONE content-padding layout listener (0.6.13
     *  audit fix): a named instance, removed before every
     *  re-add, so shell rebuilds (theme / glass changes) cannot
     *  stack another copy onto the window's observer each time. */
    private val shellLayoutListener =
        ViewTreeObserver.OnGlobalLayoutListener { fitContentPadding() }

    /** Pull-to-refresh wrapper around the shell ScrollView
     *  (0.6.13): a pull re-runs the current screen's loader. */
    private lateinit var swipeRefresh: androidx.swiperefreshlayout.widget.SwipeRefreshLayout

    /** Branded pull-to-refresh chip (0.6.14): a floating disc
     *  carrying the living EqLogo mark. The stock
     *  SwipeRefreshLayout circle is color-masked invisible and
     *  THIS is what the user sees while a pull reload runs; it
     *  springs down from the top edge and springs back out. */
    private lateinit var refreshChip: FrameLayout
    private val refreshChipHide = Runnable {
        if (::refreshChip.isInitialized) {
            Springs.translationY(refreshChip, -dp(84).toFloat(), 0.85f, 700f, instant = springsOff())
            handler.postDelayed({
                if (::refreshChip.isInitialized) refreshChip.visibility = View.GONE
            }, 240)
        }
    }

    /** The live Search screen's re-run hook + last query
     *  (0.6.13): pull-to-refresh on Search re-runs the visible
     *  search instead of rebuilding the screen and losing it. */
    private var searchRerun: (() -> Unit)? = null

    /** 0.6.17: bridges from the search screen's local closures
     *  to activity level. The screen assigns both when it builds;
     *  suggestion and history rows (built inside those closures)
     *  submit through [applySearchQuery] because a local function
     *  cannot be called before its declaration point. */
    private var searchRunSearch: ((String) -> Unit)? = null
    private var searchInput: EditText? = null

    /** Submit [q] as a search from a suggestion/history row:
     *  fill the field, run the search, drop the keyboard. */
    private fun applySearchQuery(q: String) {
        val field = searchInput ?: return
        field.setText(q)
        field.setSelection(q.length)
        searchRunSearch?.invoke(q)
        val imm = getSystemService(INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }
    private var lastSearchQuery: String = ""

    /** Builds the four overlay trees on first need (0.6.3, S7):
     *  called at the top of every overlay entry point. A shell
     *  rebuild (theme/glass change) resets the flag in showShell,
     *  so the next open rebuilds them against the fresh shell. */
    private fun ensureOverlays() {
        if (overlaysBuilt) return
        val root = shellRoot ?: return
        overlaysBuilt = true
        buildNowPlaying(root)
        buildQueueOverlay(root)
        buildLyricsOverlay(root)
        buildMenuOverlay(root)
    }

    // ---------------------------------------------------------------- shell

    private fun showShell() {
        ArtworkLoader.dataSaver = dataSaverOn()
        // Retire the previous shell's padding listener before
        // its bar is replaced (the window observer outlives the
        // view; see shellLayoutListener).
        if (::bottomBar.isInitialized) {
            bottomBar.viewTreeObserver.removeOnGlobalLayoutListener(shellLayoutListener)
        }
        val root = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    tintWithAccent(Color.rgb(44, 36, 36), 0.30f),
                    bgColor,
                    Color.rgb(9, 9, 11)
                )
            )
        }
        // System bars wear the theme too (0.6.15): onCreate set
        // them once, but a live accent change rebuilds every
        // surface EXCEPT the window's — the body went green
        // while the status strip kept the previous theme's dark
        // wine/purple. showShell is the one funnel every shell
        // (re)build passes through, so the bars re-tint here,
        // from the same bgColor the header sits on: the top of
        // the screen is continuous with the app body.
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor

        val scroll = ScrollView(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(196))
        }
        scroll.addView(content, LinearLayout.LayoutParams(-1, -2))
        // Pull-to-refresh (0.6.13): EVERY screen rides this one
        // ScrollView, so wrapping it once gives Home, Search,
        // Library, Downloads and the pushed pages a working
        // reload — a pull re-runs the current screen's loader.
        swipeRefresh = androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this).apply {
            addView(scroll, ViewGroup.LayoutParams(-1, -1))
            // 0.6.14: the STOCK circle is masked out (transparent
            // spinner on a transparent disc) — the gesture and
            // the list's pull-down travel are SwipeRefreshLayout's,
            // the visible loader is the branded chip below.
            setColorSchemeColors(Color.TRANSPARENT)
            setProgressBackgroundColorSchemeColor(Color.TRANSPARENT)
            setOnRefreshListener { onPullRefresh() }
        }
        root.addView(swipeRefresh, FrameLayout.LayoutParams(-1, -1))
        // 0.6.9 glass: the chrome blur snapshot refreshes ~250ms
        // after scrolling settles (never per frame — see
        // GlassBlur.kt for the trade-off).
        shellScroll = scroll
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            // 0.6.10: 500ms settle, not 250 — the recapture is
            // decorative, a tap or the next scroll must never
            // queue behind it, and a longer settle coalesces
            // fling-stop-fling bursts into one capture.
            handler.removeCallbacks(chromeBlurRefresh)
            handler.postDelayed(chromeBlurRefresh, 500)
        }

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }

        // ---- mini player ----
        // v6: a SOLID dark bar like the Spotify inspo (art, title,
        // artist, play/next). Glass effects (Settings, default on)
        // swap the solid fill for the blurred-snapshot glass
        // (0.6.9); off restores the solid bar exactly. Real actions
        // unchanged: tap opens Now Playing, swipe skips.
        mini = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (glassOn()) GlassBlurDrawable(
                dp(26).toFloat(), dp(1).toFloat(),
                { chromeBlurBmp },
                { glassTinted(Color.argb(88, 20, 20, 26)) },
                { Color.argb(150, 255, 255, 255) },
                highlight = true
            ).also { miniGlass = it } else solidBg(26f, surface2)
            setPadding(dp(10), dp(10), dp(14), dp(10))
            elevation = dp(12).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(26).toFloat())
                }
            }
            setOnClickListener { if (current != null) showNowPlaying() }
        }
        miniArtwork = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 12)
        }
        mini.addView(miniArtwork, LinearLayout.LayoutParams(dp(44), dp(44)))
        val miniText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(11), 0, dp(6), 0)
        }
        miniTitle = label("Nothing playing", 15f, Color.WHITE, semiboldTf)
        miniArtist = label("", 13f, white55)
        miniText.addView(miniTitle)
        miniText.addView(miniArtist)
        mini.addView(miniText, LinearLayout.LayoutParams(0, -2, 1f))
        miniPlayButton = icon(R.drawable.ic_play, Color.WHITE).apply {
            contentDescription = "Play"
            setOnClickListener { tick(this); togglePlayback() }
        }
        mini.addView(miniPlayButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        miniNextButton = icon(R.drawable.ic_next, Color.WHITE).apply {
            contentDescription = "Next track"
            setOnClickListener { playNext() }
        }
        mini.addView(miniNextButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        // 0.6.9: mini transport joins the shared press system
        // (play = primary spring). The container's own swipe
        // listener is untouched — press attaches to the buttons.
        MotionPress.attach(miniPlayButton, primary = true) { springsOff() }
        MotionPress.attach(miniNextButton, primary = false) { springsOff() }
        visualizerView = visualizer(permanent = true).apply {
            // State comes from updateVisualizerState() (setting AND
            // actual playback); starting hidden avoids showing "playing"
            // bars before anything has ever played.
            visibility = View.GONE
        }
        mini.addView(visualizerView)
        // Swipe left/right on the mini player skips tracks (iOS 26.1
        // behavior, spec §1.1); a plain tap still opens Now Playing.
        var miniDownX = 0f
        mini.setOnTouchListener { _, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    miniDownX = e.x
                    miniGlass?.onPress(e.x, e.y)
                    Springs.scale(mini, 0.982f, 0.72f, 900f, instant = springsOff())
                    false
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    miniGlass?.onRelease()
                    Springs.scale(mini, 1f, 0.62f, 900f, instant = springsOff())
                    false
                }
                android.view.MotionEvent.ACTION_UP -> {
                    miniGlass?.onRelease()
                    Springs.scale(mini, 1f, 0.62f, 900f, instant = springsOff())
                    val dx = e.x - miniDownX
                    when {
                        dx < -dp(48) -> {
                            playNext()
                            true
                        }
                        dx > dp(48) -> {
                            playPrevious()
                            true
                        }
                        else -> false
                    }
                }
                else -> false
            }
        }
        // Thin progress line along the mini player's bottom edge
        // (inspo), plus the buffering state: while a track resolves
        // or buffers, the line goes indeterminate.
        miniWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Born collapsed (0.6.15): no track is loaded at
            // shell build, and the mini player only exists once
            // one is. refreshPlaybackUi owns the visibility from
            // here — it re-shows the wrap on the theme/glass
            // rebuilds that land here mid-playback.
            visibility = View.GONE
        }
        val miniLp = LinearLayout.LayoutParams(-1, dp(58))
        miniWrap.addView(mini, miniLp)
        // Compact sizing is applied by the one helper the
        // Settings toggle also calls (0.6.13): build and toggle
        // can no longer disagree about the geometry.
        applyMiniSize()
        miniProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            setPadding(0, 0, 0, 0)
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(Color.argb(50, 255, 255, 255))
        }
        val mpLp = LinearLayout.LayoutParams(-1, dp(3))
        mpLp.setMargins(dp(20), dp(2), dp(20), 0)
        miniWrap.addView(miniProgress, mpLp)
        val wrapLp = LinearLayout.LayoutParams(-1, -2)
        wrapLp.setMargins(0, 0, 0, 0)
        bottomBar.addView(miniWrap, wrapLp)

        // ---- flat black tab bar (Spotify inspo) ----
        // 0.6.1: translucent glass-dark while glass is on.
        val nav = FrameLayout(this).apply {
            tabBarView = this
            // 0.6.9: the same blurred snapshot as the bottom bar
            // (aligned by window coordinates, so the two read as
            // one pane), under a slightly lighter tint.
            elevation = dp(14).toFloat()
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(32).toFloat())
                }
            }
            if (glassOn()) {
                background = GlassBlurDrawable(
                    dp(32).toFloat(), dp(1).toFloat(),
                    { chromeBlurBmp },
                    { glassTinted(Color.argb(80, 18, 18, 24)) },
                    { Color.argb(140, 255, 255, 255) },
                    highlight = true
                )
            } else {
                // Theme-derived surface (0.6.15): the bar used to
                // be flat black whatever the theme, a hard seam
                // under the tinted body. It now sits on the same
                // accent-mixed surface family as the cards.
                background = GradientDrawable().apply {
                    setColor(surface)
                    cornerRadius = dp(32).toFloat()
                    setStroke(dp(1), Color.argb(36, 255, 255, 255))
                }
            }
            // Breathing room (0.6.15): 2dp top/bottom read as
            // cramped against the 52dp cells.
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val pill = View(this).apply {
            background = if (glassOn()) GlassBlurDrawable(
                dp(26).toFloat(), dp(1).toFloat(),
                { chromeBlurBmp },
                { Color.argb(96, 255, 255, 255) },
                { Color.argb(190, 255, 255, 255) },
                highlight = true
            ) else GradientDrawable().apply {
                setColor(Color.argb(38, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
            isClickable = false
            isFocusable = false
        }
        tabPill = pill
        nav.addView(pill, FrameLayout.LayoutParams(dp(60), dp(52)).apply {
            leftMargin = dp(6)
            topMargin = dp(6)
        })
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        nav.addView(tabRow, FrameLayout.LayoutParams(-1, -1))
        nav.post { layoutTabPill(instant = true) }
        val tabs = listOf(
            Triple("Home", R.drawable.ic_home, Runnable { showHome() }),
            Triple("Search", R.drawable.ic_search, Runnable { showSearch() }),
            Triple("Library", R.drawable.ic_library, Runnable { showLibrary() }),
            Triple("Downloads", R.drawable.ic_download, Runnable { showDownloads() }),
            Triple("Settings", R.drawable.ic_settings, Runnable { showSettings() })
        )
        tabs.forEach { (name, iconRes, action) ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = name
                // 0.6.15: tightened from 7/5 — the selected-tab
                // dot joined the cell, and glyph + label + dot
                // must fit the 52dp cell without clipping.
                setPadding(0, dp(5), 0, dp(5))
                setOnClickListener {
                    // Already sitting on this tab's root: a repeat
                    // tap is a no-op instead of a full rebuild of
                    // the screen the user is looking at (0.6.10).
                    // Pushed screens have displayedRootTab == null
                    // and Settings is never a retained root, so
                    // both still route through action.run() here.
                    if (name == activeTab && displayedRootTab == name) {
                        return@setOnClickListener
                    }
                    tick(this)
                    setActiveTab(name)
                    action.run()
                }
            }
            // Press motion (0.6.10): the cell itself answers the
            // finger — down springs it to 0.92, release springs
            // it back — through the shared MotionPress helper,
            // whose listener never consumes the event, so the
            // click above still fires exactly once.
            MotionPress.attach(box, primary = false) { springsOff() }
            // Defense in depth at the reported surface (0.6.10):
            // neither child may eat the cell's touches — the
            // glyph and the label are display only, the BOX is
            // the tab button. (icon() no longer marks glyphs
            // clickable either; see its comment.)
            val iv = icon(iconRes, white55).apply {
                isClickable = false
                isFocusable = false
            }
            val tv = label(name, 10f, white55, mediumTf).apply {
                gravity = Gravity.CENTER
                isClickable = false
                isFocusable = false
            }
            box.addView(iv, LinearLayout.LayoutParams(dp(23), dp(23)))
            box.addView(tv)
            // Selected-tab dot (0.6.15): a small accent bead
            // under the label of the active tab — the third
            // signal next to the accent glyph and label, so the
            // selection reads at a glance. Invisible (not gone)
            // on inactive tabs: the cells keep one geometry.
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
                visibility = View.GONE
                isClickable = false
                isFocusable = false
            }
            val dotLp = LinearLayout.LayoutParams(dp(4), dp(4))
            dotLp.topMargin = dp(3)
            box.addView(dot, dotLp)
            tabRow.addView(box, LinearLayout.LayoutParams(0, dp(52), 1f))
            tabViews[name] = Triple(box, iv, tv)
            tabDots[name] = dot
        }
        val navLp = LinearLayout.LayoutParams(-1, dp(64))
        navLp.topMargin = dp(8)
        bottomBar.addView(nav, navLp)
        val barLp = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        barLp.setMargins(dp(12), 0, dp(12), dp(10))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val navBottom = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            barLp.bottomMargin = dp(10) + navBottom
            bottomBar.layoutParams = barLp
            insets
        }
        val bottomFade = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.argb(238, 10, 10, 12))
            )
            isClickable = false
            isFocusable = false
        }
        root.addView(
            bottomFade,
            FrameLayout.LayoutParams(-1, dp(200), Gravity.BOTTOM)
        )
        root.addView(bottomBar, barLp)

        // Branded refresh chip (0.6.14): parked above the top
        // edge, springs into view while a pull-to-refresh runs.
        refreshChip = FrameLayout(this).apply {
            background = solidBg(26f, surface2)
            elevation = dp(12).toFloat()
            visibility = View.GONE
            translationY = -dp(84).toFloat()
        }
        val refreshLogo = EqLogoView(this).apply {
            motionAllowed = { !activityStopped && !reduceMotion() }
            playingProvider = { isPlayingSafe() }
            contentDescription = "Refreshing"
        }
        refreshChip.addView(
            refreshLogo,
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
        )
        val chipLp = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        chipLp.topMargin = dp(16)
        root.addView(refreshChip, chipLp)

        // 0.6.3 (audit S7): the four overlay trees (Now Playing,
        // queue, lyrics, menu) are NOT built here anymore. They
        // cost real tree-building time at every startup and shell
        // rebuild for surfaces a session may never open.
        // ensureOverlays() builds them on first open instead —
        // every overlay entry point calls it, and the guarded
        // readers (onBackPressed, refreshPlaybackUi, the state
        // sync) already skip uninitialized overlays by design.
        shellRoot = root
        overlaysBuilt = false
        setContentView(root)
        setActiveTab("Home")
        // Re-fit on EVERY bar layout, not one posted runnable: the v4
        // post{} could fire before the bars were measured (height 0,
        // guard kept the stale default), and later height changes
        // (compact mini-player) were only covered if a post happened
        // to land after layout. A layout listener cannot miss.
        // 0.6.13: the listener is a NAMED instance, removed from
        // the OLD bar's observer at the top of showShell() —
        // shell rebuilds share the window's observer, and the
        // old anonymous listeners stacked one per rebuild.
        bottomBar.viewTreeObserver.addOnGlobalLayoutListener(shellLayoutListener)
        bottomBar.post { fitContentPadding() }
        // 0.6.9 glass: register the blurred chrome surfaces and
        // take the first snapshot once the shell is laid out.
        chromeBlurViews = if (glassOn()) listOf(mini, nav, pill) else emptyList()
        bottomBar.post { refreshChromeBlur() }
    }

    private var lastFitPadding = -1

    /**
     * Sizes the scroll content's bottom inset from the MEASURED floating
     * bars (mini player + tab bar) plus breathing room, so the last rows
     * can always scroll fully clear of both bars on any device. (v3 used
     * a fixed guess and rows ended up hidden underneath.) Guarded
     * against re-applying the same value, which would loop layouts.
     */
    private fun fitContentPadding() {
        if (!::bottomBar.isInitialized || !::content.isInitialized) return
        val target = bottomBar.height + dp(28)
        if (bottomBar.height > 0 && target != lastFitPadding) {
            lastFitPadding = target
            content.setPadding(dp(20), dp(10), dp(20), target)
        }
    }

    /**
     * The mini player's two sizes, applied from ONE place
     * (0.6.13 audit fix): normal 58dp (42dp artwork + 8dp
     * vertical padding each side); compact 52dp — the artwork
     * stays 42dp and the vertical padding tightens to 5dp, so
     * the contents FIT instead of clipping (the old compact
     * height was 48dp over the same 58dp of content). The
     * Settings toggle only flipped the height before, and
     * nothing re-ran when it changed mid-session beyond that
     * one layout param; height + padding now move together,
     * and the layout listener re-fits the content inset.
     */
    private fun applyMiniSize() {
        if (!::mini.isInitialized) return
        val compact = getPreferences(MODE_PRIVATE)
            .getBoolean("setting_Compact mini-player", false)
        val lp = mini.layoutParams as? LinearLayout.LayoutParams ?: return
        lp.height = dp(if (compact) 56 else 64)
        mini.layoutParams = lp
        val vPad = if (compact) dp(6) else dp(10)
        mini.setPadding(dp(10), vPad, dp(14), vPad)
    }

    /**
     * Pull-to-refresh (0.6.13): re-runs the CURRENT screen's own
     * loader — the same functions Retry uses. Tab roots rebuild
     * fresh (their retained trees are dropped first, or the
     * "refresh" would just re-attach the old tree); Search
     * re-runs its visible query through the live screen's hook;
     * pushed pages (artist / album / playlist / …) re-render
     * through the back-stack entry that built them. The spinner
     * stops on a short delay: the loaders render into the same
     * tree in place, and none exposes a completion callback.
     */
    private fun onPullRefresh() {
        // Branded loader in, stock circle already masked: the
        // chip springs down as the reload starts and springs
        // back when the (fixed-delay) refresh window closes.
        if (::refreshChip.isInitialized) {
            handler.removeCallbacks(refreshChipHide)
            refreshChip.visibility = View.VISIBLE
            Springs.translationY(refreshChip, 0f, 0.8f, 620f, instant = springsOff())
        }
        when (displayedRootTab) {
            "Home" -> buildHome(warmRefresh = true)
            "Search" -> {
                val rerun = searchRerun
                if (rerun != null && lastSearchQuery.isNotBlank()) {
                    rerun()
                } else {
                    retainedRoots.remove("Search")
                    showSearch()
                }
            }
            "Library" -> refreshLibraryAfterMutation()
            "Downloads" -> {
                retainedRoots.remove("Downloads")
                showDownloads()
            }
            else -> navStack.lastOrNull()?.restore?.invoke()
        }
        handler.postDelayed({
            if (::swipeRefresh.isInitialized) swipeRefresh.isRefreshing = false
            refreshChipHide.run()
        }, 1100)
    }

    private fun setActiveTab(name: String) {
        val changed = activeTab != name
        activeTab = name
        tabViews.forEach { (tabName, views) ->
            val (box, iv, tv) = views
            // No pill — and since 0.6.11 the ACTIVE tab wears
            // the theme accent (was pure white for every theme):
            // the chrome itself now shows which theme you picked.
            // Inactive stays #B3B3B3.
            if (tabName == name) {
                iv.setColorFilter(Color.WHITE)
                tv.setTextColor(Color.WHITE)
                // Refined selection (0.6.15): the active label
                // steps up a weight and the dot bead appears —
                // glyph, label and bead all carry the accent.
                tv.typeface = semiboldTf
                box.background = null
                tabDots[tabName]?.visibility = View.GONE
                // Active-tab pop (0.6.10): the newly selected
                // glyph springs from 0.78 to full size on the
                // fast secondary press spring, so the tap gets a
                // visible answer inside the tab bar itself, the
                // same frame the color flips. Only on an actual
                // change — re-asserting the current tab (shell
                // rebuilds, the Settings shortcut) stays still.
                // Motion off: scale pinned at 1, no spring runs.
                if (changed && !springsOff()) {
                    iv.scaleX = 0.78f
                    iv.scaleY = 0.78f
                    Springs.scale(iv, 1f, 0.70f, 900f, instant = false)
                } else {
                    iv.scaleX = 1f
                    iv.scaleY = 1f
                }
            } else {
                iv.setColorFilter(white55)
                tv.setTextColor(white55)
                tv.typeface = mediumTf
                box.background = null
                tabDots[tabName]?.visibility = View.GONE
                iv.scaleX = 1f
                iv.scaleY = 1f
            }
        }
        layoutTabPill(instant = !changed)
    }

    private fun layoutTabPill(instant: Boolean) {
        val pill = tabPill ?: return
        val bar = tabBarView ?: return
        val idx = tabOrder.indexOf(activeTab).coerceAtLeast(0)
        if (bar.width <= 0) {
            bar.post { layoutTabPill(instant = true) }
            return
        }
        val cell = (bar.width - dp(12)) / tabOrder.size
        val lp = pill.layoutParams as FrameLayout.LayoutParams
        if (lp.width != cell) {
            lp.width = cell
            pill.layoutParams = lp
        }
        val target = (cell * idx).toFloat()
        if (instant || springsOff()) {
            Springs.cancelProperty(pill, DynamicAnimation.TRANSLATION_X)
            pill.translationX = target
        } else {
            Springs.animate(
                pill, DynamicAnimation.TRANSLATION_X, target,
                0.85f, 620f, instant = false
            )
            pill.scaleX = 1.04f
            pill.scaleY = 1.05f
            Springs.scale(pill, 1f, 0.62f, 900f, instant = false)
        }
    }

    private fun tick(view: View) {
        view.performHapticFeedback(
            android.view.HapticFeedbackConstants.VIRTUAL_KEY
        )
    }

    /** Pill action button: filled accent or glass, per page action rows. */
    private fun pillButton(text: String, filled: Boolean, onClick: () -> Unit): TextView {
        return label(text, 15f, Color.WHITE, boldTf).apply {
            gravity = Gravity.CENTER
            background = if (filled) {
                GradientDrawable().apply {
                    setColor(accent)
                    cornerRadius = dp(999).toFloat()
                }
            } else {
                solidBg(999f, surface2)
            }
            isClickable = true
            setOnClickListener { onClick() }
            // 0.6.9: page primary buttons join the shared press
            // system at the helper, so every pill in the app
            // answers a tap the same way (filled = primary spring).
            MotionPress.attach(this, primary = filled) { springsOff() }
        }
    }

    /** Solid rounded fill (Spotify surfaces are flat, not glass). */
    private fun solidBg(radiusDp: Float, fill: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp.toInt()).toFloat()
        }

    // ------------------------------------------------------------ v6.1: glass

    /** Glass effects toggle (Settings > Appearance, default ON).
     *  0.6.9 rework (field verdict on the old treatment: "looks
     *  cheap"): when ON, the two small floating chrome surfaces
     *  (mini player + the bottom/tab bar) frost over a REAL
     *  blurred snapshot of the content behind them (GlassBlur.kt)
     *  under an artwork-tinted fill — no painted sheen band, no
     *  fake translucent gradient. Now Playing's zones keep their
     *  lighter fill over the genuinely blurred artwork backdrop.
     *  Sheets are solid in BOTH modes (Spotify style). When OFF,
     *  every surface is exactly the v6 solid it was before 0.6.9:
     *  same solidBg calls, same colors, same black bars. */
    private fun glassOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Glass effects", true)

    private var sheetBlurBmp: Bitmap? = null
    private var sheetBlurToken = 0

    private fun captureSheetBlur(onDone: () -> Unit) {
        if (!glassOn()) return
        val src = shellRoot ?: return
        if (src.width <= 0 || src.height <= 0) return
        val raw = try {
            GlassCapture.captureRaw(src)
        } catch (_: Throwable) {
            null
        } ?: return
        val token = ++sheetBlurToken
        try {
            fetchPool.execute {
                val bmp = try {
                    GlassCapture.blur(raw)
                } catch (_: Throwable) {
                    raw.recycle()
                    null
                } ?: return@execute
                runOnUiThread {
                    if (token != sheetBlurToken) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    val old = sheetBlurBmp
                    sheetBlurBmp = bmp
                    if (old != null && old !== bmp) old.recycle()
                    onDone()
                }
            }
        } catch (_: Throwable) {
            raw.recycle()
        }
    }

    private fun glassifyDialog(dialog: android.app.AlertDialog) {
        if (!glassOn()) return
        val w = dialog.window ?: return
        w.setBackgroundDrawable(
            glassBg(
                24f,
                glassTinted(Color.argb(232, 44, 44, 52)),
                glassTinted(Color.argb(238, 28, 28, 34)),
                Color.argb(72, 255, 255, 255)
            )
        )
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            w.attributes = w.attributes.apply { blurBehindRadius = dp(48) }
        }
        w.setDimAmount(0.45f)
    }

    // ---- 0.6.9 glass state ----
    /** The blurred snapshot the floating chrome frosts over;
     *  recaptured at discrete moments only (refreshChromeBlur). */
    private var chromeBlurBmp: Bitmap? = null
    /** Views whose backgrounds draw [chromeBlurBmp] (bottom bar,
     *  mini player, nav) — invalidated on recapture / tint change. */
    private var chromeBlurViews: List<View> = emptyList()
    /** The shell's scroll view: the snapshot's source. */
    private var shellScroll: ScrollView? = null
    private val chromeBlurRefresh = Runnable { refreshChromeBlur() }
    /** Monotonic capture token (0.6.10): a background blur result
     *  is applied only while it is still the newest capture;
     *  superseded results are recycled, never swapped in. */
    private var chromeBlurToken = 0

    /** Recaptures the chrome blur snapshot from the shell content
     *  and repaints the chrome. Called on shell build, screen
     *  change, scroll settle and track change — never per frame.
     *  0.6.10 split: the UI thread does ONLY the 96px draw; the
     *  box-blur pixel loops run on the fetch pool and the finished
     *  bitmap hops back for the swap. In 0.6.9 the whole capture
     *  ran synchronously on the UI thread at exactly the moments
     *  the user was tapping and scrolling, which was a standing
     *  source of "the app feels unresponsive" jank on the G95. */
    private fun refreshChromeBlur() {
        if (!glassOn()) return
        val src = shellScroll ?: return
        if (src.width <= 0 || src.height <= 0) return
        val raw = try {
            GlassCapture.captureRaw(src)
        } catch (_: Throwable) {
            null
        } ?: return
        val token = ++chromeBlurToken
        try {
            fetchPool.execute {
                val bmp = try {
                    GlassCapture.blur(raw)
                } catch (_: Throwable) {
                    raw.recycle()
                    null
                } ?: return@execute
                runOnUiThread {
                    if (token != chromeBlurToken) {
                        bmp.recycle()
                        return@runOnUiThread
                    }
                    val old = chromeBlurBmp
                    chromeBlurBmp = bmp
                    if (old != null && old !== bmp) old.recycle()
                    chromeBlurViews.forEach { it.invalidate() }
                }
            }
        } catch (_: Throwable) {
            // Pool shut down (activity dying): drop the raw frame.
            raw.recycle()
        }
    }

    /** [base] glass fill with the current artwork's dominant
     *  color mixed into its RGB at low strength (alpha kept):
     *  the pane carries the song's color instead of dead grey.
     *  Returns [base] unchanged when ambient is off or no color
     *  has been extracted yet. */
    private fun glassTinted(base: Int): Int {
        val c = if (ambientOn()) ambientColor else null
        if (c == null) return base
        val f = 0.22f
        return Color.argb(
            Color.alpha(base),
            (Color.red(c) * f + Color.red(base) * (1f - f)).toInt(),
            (Color.green(c) * f + Color.green(base) * (1f - f)).toInt(),
            (Color.blue(c) * f + Color.blue(base) * (1f - f)).toInt()
        )
    }

    /** A single soft fill + hairline rim (0.6.9: the layered
     *  sheen band of 0.6.1–0.6.8 is deleted — a painted shine on
     *  every surface was the core of the "cheap" read). */
    private fun glassBg(
        radiusDp: Float,
        top: Int,
        bottom: Int,
        stroke: Int
    ): Drawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, bottom)
        ).apply {
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setStroke(dp(1), stroke)
        }
    }

    /** Glass over Now Playing's genuinely blurred backdrop: the
     *  art behind is already soft, so the fill can go lighter —
     *  artwork-tinted now, with a subtler rim. */
    private fun npGlass(radiusDp: Float): Drawable =
        glassBg(
            radiusDp,
            glassTinted(Color.argb(150, 58, 58, 66)),
            glassTinted(Color.argb(120, 30, 30, 36)),
            Color.argb(88, 255, 255, 255)
        )

    /** Toggling glass rebuilds the shell + current screen (the
     *  same live-apply path as the theme accent): backgrounds are
     *  chosen at build time, and playback is never touched. */
    private fun applyGlassChange() {
        // Same rule as the accent: glass fills are chosen at build
        // time, so retained trees retire on a glass toggle.
        retainedRoots.clear()
        val tab = activeTab
        showShell()
        when (tab) {
            "Search" -> showSearch()
            "Library" -> showLibrary()
            "Downloads" -> showDownloads()
            "Settings" -> showSettings()
            else -> showHome()
        }
        setActiveTab(tab)
        refreshPlaybackUi()
    }

    // ------------------------------------------------------------ v6 theme color

    private fun loadAccentPref() {
        val p = getPreferences(MODE_PRIVATE)
        if (p.contains("theme_accent")) {
            accentColor = p.getInt("theme_accent", accentColor)
        }
    }

    /**
     * Applies a new theme accent: persists it, swaps the variable,
     * and rebuilds the shell + current screen so every view picks
     * the new hue up LIVE. Only views are rebuilt — the player
     * engine, queue and downloads are untouched, and any open
     * overlay (Now Playing, menus) closes.
     */
    private fun applyAccent(color: Int, hue: Float?) {
        // Retained trees carry build-time accent tints: a theme
        // change retires them all.
        retainedRoots.clear()
        accentColor = color
        val e = getPreferences(MODE_PRIVATE).edit().putInt("theme_accent", color)
        if (hue != null) e.putFloat("theme_hue", hue)
        e.apply()
        val tab = activeTab
        showShell()
        when (tab) {
            "Search" -> showSearch()
            "Library" -> showLibrary()
            "Downloads" -> showDownloads()
            "Settings" -> showSettings()
            else -> showHome()
        }
        setActiveTab(tab)
        refreshPlaybackUi()
    }

    /** Display name of the current theme accent (Settings row). */
    private fun themeName(): String = when (accentColor) {
        Color.rgb(29, 185, 84) -> "Spotify Green"
        Color.rgb(252, 60, 68) -> "arzxsh Red"
        Color.rgb(125, 42, 232) -> "Violet"
        Color.rgb(39, 136, 227) -> "Blue"
        Color.rgb(255, 159, 10) -> "Amber"
        Color.rgb(241, 91, 181) -> "Pink"
        else -> "Custom hue"
    }

    /** Theme picker: preset swatches + a 0–360 hue slider. */
    private fun showThemeSheet() {
        val presets = listOf(
            "Spotify Green" to Color.rgb(29, 185, 84),
            "arzxsh Red" to Color.rgb(252, 60, 68),
            "Violet" to Color.rgb(125, 42, 232),
            "Blue" to Color.rgb(39, 136, 227),
            "Amber" to Color.rgb(255, 159, 10),
            "Pink" to Color.rgb(241, 91, 181)
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        box.addView(label("Presets", 13f, white50, semiboldTf))
        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        presets.forEach { (name, color) ->
            val sw = View(this).apply {
                background = GradientDrawable().apply {
                    setColor(color)
                    shape = GradientDrawable.OVAL
                    if (color == accentColor) {
                        setStroke(dp(2), Color.WHITE)
                    }
                }
                contentDescription = name
                isClickable = true
                setOnClickListener {
                    applyAccent(color, null)
                    Toast.makeText(this@MainActivity, "Theme: $name", Toast.LENGTH_SHORT).show()
                }
            }
            val lp = LinearLayout.LayoutParams(dp(40), dp(40))
            lp.marginEnd = dp(12)
            swatchRow.addView(sw, lp)
        }
        // 0.6.13: six 40dp swatches + margins overflow narrow
        // screens and the last preset was CLIPPED — the row now
        // scrolls horizontally instead of truncating.
        val swatchScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(swatchRow)
        }
        box.addView(swatchScroll)
        val hueNow = getPreferences(MODE_PRIVATE).getFloat("theme_hue", 145f)
        val hueLabel = label("Custom hue · ${hueNow.toInt()}°", 13f, white50, semiboldTf)
        val hlLp = LinearLayout.LayoutParams(-1, -2)
        hlLp.topMargin = dp(16)
        box.addView(hueLabel, hlLp)
        val hueSeek = SeekBar(this).apply {
            max = 360
            progress = hueNow.toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    hueLabel.text = "Custom hue · $progress°"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val h = progress.toFloat()
                    // Vivid but readable on near-black: high value,
                    // strong-but-not-neon saturation.
                    val c = Color.HSVToColor(floatArrayOf(h, 0.72f, 0.92f))
                    applyAccent(c, h)
                }
            })
        }
        box.addView(hueSeek, LinearLayout.LayoutParams(-1, -2))
        box.addView(
            label(
                "Applies live to active states, progress, toggles and buttons. " +
                    "Changing it closes any open player or menu view; playback keeps going.",
                12.5f, white50
            )
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Theme color")
            .setView(box)
            .setPositiveButton("Done") { _, _ -> showSettings() }
            .show().also { glassifyDialog(it) }
    }

    // ------------------------------------------------------------ v6 skeletons

    /**
     * One skeleton placeholder block. All blocks on screen pulse
     * from ONE shared animator (alpha only, no layout, no bitmaps —
     * cheap on the Helio G95); under Reduce Motion they sit static.
     * Blocks must be added to a LinearLayout (their layout params
     * are LinearLayout params).
     */
    private fun skelBlock(heightDp: Int, radiusDp: Int = 12, widthDp: Int = -1): View {
        val v = View(this).apply {
            background = solidBg(radiusDp.toFloat(), surface2)
            alpha = 0.5f
        }
        v.layoutParams = if (widthDp > 0) {
            LinearLayout.LayoutParams(dp(widthDp), dp(heightDp))
        } else {
            LinearLayout.LayoutParams(-1, dp(heightDp))
        }
        skeletonViews.add(v)
        startSkeletonPulse()
        return v
    }

    /** Skeleton twin of a track row: 52dp art square + two bars. */
    private fun skelRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        row.addView(skelBlock(52, 9, 52))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(skelBlock(13, 6, 170))
        val sub = skelBlock(11, 6, 110)
        (sub.layoutParams as LinearLayout.LayoutParams).topMargin = dp(7)
        text.addView(sub)
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun skelRows(target: LinearLayout, count: Int) {
        repeat(count) { i ->
            if (i > 0) target.addView(hairline())
            target.addView(skelRow())
        }
    }

    /** Section-title-width bar + rows, mirroring a real section. */
    private fun skelSection(target: LinearLayout, rows: Int) {
        val title = skelBlock(20, 8, 150)
        (title.layoutParams as LinearLayout.LayoutParams).topMargin = dp(24)
        (title.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(10)
        target.addView(title)
        skelRows(target, rows)
    }

    private fun startSkeletonPulse() {
        if (reduceMotion()) return
        if (skeletonAnimator?.isRunning == true) return
        val anim = skeletonAnimator ?: ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = 1300
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                if (skeletonViews.isEmpty()) {
                    skeletonAnimator?.cancel()
                    return@addUpdateListener
                }
                val phase = a.animatedValue as Float
                val alpha = 0.38f + 0.3f * (0.5f + 0.5f * kotlin.math.sin(phase))
                for (v in skeletonViews) v.alpha = alpha
            }
            skeletonAnimator = this
        }
        anim.start()
    }

    private fun clearSkeletons() {
        skeletonViews.clear()
        skeletonAnimator?.cancel()
    }

    /** Clips a view's content to a rounded-rect outline with a placeholder fill. */
    private fun roundedClip(v: View, cornerDp: Int) {
        v.background = GradientDrawable().apply {
            setColor(placeholder)
            cornerRadius = dp(cornerDp).toFloat()
        }
        v.clipToOutline = true
    }

    private fun icon(res: Int, tint: Int): ImageView = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        // 0.6.10 responsiveness fix: a decorative icon must NEVER
        // consume touches. This helper used to mark every icon
        // clickable + focusable, so an icon with no listener of
        // its own (the tab-bar glyphs, settings-row leading icons,
        // the downloaded badge in track rows) silently SWALLOWED
        // taps aimed at its parent — the field report "tap a tab
        // 3-4 times before it switches" was taps landing on the
        // 23dp glyph in the middle of the tab cell dying here.
        // Icons that ARE buttons get clickable back automatically:
        // View.setOnClickListener sets clickable=true when a
        // listener is attached, which every button call site does.
        isClickable = false
        isFocusable = false
        // No Material ripple on player controls / chrome (spec §13.4):
        // feedback there is glyph swap + scale, handled at the call site.
    }

    /** Rectangular ripple press feedback for list rows. */
    private fun View.rippleRect() {
        val tv = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            setBackgroundResource(tv.resourceId)
        }
    }

    // ---------------------------------------------------------------- home

    private fun showHome() {
        navRoot("tab:home") { showHome() }
        // Retention (0.6.1): a built Home returns INSTANTLY — no
        // fetch, no skeleton. Past the ~30 min TTL it still
        // returns instantly, and a background refresh swaps fresh
        // data in when ready (stale-while-revalidate): a warm
        // screen is never blanked.
        if (restoreRoot("Home")) {
            val entry = retainedRoots["Home"]
            if (entry != null &&
                System.currentTimeMillis() - entry.builtAtMs > homeTtlMs
            ) {
                buildHome(warmRefresh = true)
            }
            return
        }
        buildHome(warmRefresh = false)
    }

    private fun buildHome(warmRefresh: Boolean) {
        navRoot("tab:home") { showHome() }
        val gen = ++generation
        val warmToken = if (warmRefresh) ++homeWarmToken else homeWarmToken
        // Cold builds show the skeleton twin of the real home
        // layout (quick-pick grid + card shelves at the same
        // geometry), never a bare "Loading…" line. Warm refreshes
        // build NO skeleton: the retained tree stays on screen
        // untouched until the swap.
        val skeleton: LinearLayout? = if (warmRefresh) {
            null
        } else {
            beginScreen(greetingTitle(), showAvatar = true)
            displayedRootTab = "Home"
            homeMainDone = false
            homeMixPending = false
            val sk = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            // Quick-pick grid twin: two rows of two 56dp chips.
            repeat(2) { r ->
                val rowL = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val rowLp = LinearLayout.LayoutParams(-1, dp(56))
                rowLp.topMargin = if (r == 0) dp(18) else dp(8)
                rowL.layoutParams = rowLp
                repeat(2) { c ->
                    val cell = skelBlock(56, 14)
                    val cellLp = LinearLayout.LayoutParams(0, dp(56), 1f)
                    if (c == 1) cellLp.marginStart = dp(8)
                    cell.layoutParams = cellLp
                    rowL.addView(cell)
                }
                sk.addView(rowL)
            }
            // Shelf twins: title bar + one card-height block.
            repeat(2) {
                val t = skelBlock(20, 8, 150)
                (t.layoutParams as LinearLayout.LayoutParams).topMargin = dp(24)
                (t.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(10)
                sk.addView(t)
                sk.addView(skelBlock(150, 12))
            }
            content.addView(sk)
            sk
        }
        val mode = sourceMode()
        executor.execute {
            val audius = fetch("/tracks/trending?limit=25")
            var charts: YtmCharts? = null
            var chartsErr: String? = null
            // Audius mode fires no YouTube calls at all.
            if (mode != "audius") {
                try {
                    charts = YtmApi.charts()
                } catch (t: Throwable) {
                    chartsErr = shortErr(t)
                }
            }
            runOnUiThread {
                if (warmRefresh) {
                    // SWR swap: only while the warm Home is still
                    // on screen, and only for the latest refresh.
                    // The wipe + render happen inside this one
                    // block, so no blank or skeleton frame exists.
                    if (warmToken != homeWarmToken || displayedRootTab != "Home") {
                        return@runOnUiThread
                    }
                    retainedRoots["Home"]?.builtAtMs = System.currentTimeMillis()
                    beginScreen(greetingTitle(), showAvatar = true)
                    displayedRootTab = "Home"
                    homeMixPending = false
                } else {
                    if (gen != generation) return@runOnUiThread
                    if (skeleton != null) content.removeView(skeleton)
                    clearSkeletons()
                }
                // The render below runs to completion inside this
                // block (UI-thread atomic), so "main done" can be
                // set now: a tab switch can only be processed after
                // the render has fully landed.
                homeMainDone = true
                var any = false
                if (audius != null && audius.isNotEmpty()) {
                    tracks.clear()
                    tracks.addAll(audius)
                }
                // Spotify-style home (0.6.13): NO hero card. The
                // page opens with the quick-pick grid (his own
                // stuff, local and instant), then card shelves.
                // Greeting + avatar live in the header beginScreen
                // already drew.
                // Greeting subtitle (0.6.15): the quiet line
                // directly under the header's big greeting,
                // before any shelf. Both render paths (cold and
                // warm swap) converge here, below beginScreen.
                content.addView(
                    label(greetingSubtitle(), 15f, white55).apply {
                        val lp = LinearLayout.LayoutParams(-1, -2)
                        lp.topMargin = dp(3)
                        layoutParams = lp
                    }
                )
                content.addView(moodChipsRow())
                val picks = homeQuickPicks()
                if (picks.isNotEmpty()) {
                    content.addView(quickPickGrid(picks))
                    any = true
                }
                // Shelf dedupe (0.6.15): one track, one Home
                // appearance. Quick picks claim their tracks
                // first; every later LOCAL shelf (Jump back in,
                // Made for tonight, the unified rail) filters
                // against the claimed set and claims its own,
                // so the same song can no longer stare at him
                // from two shelves at once.
                val shownTracks = HashSet<String>()
                picks.forEach { pick ->
                    pick.track?.let { shownTracks.add(trackKey(it)) }
                }
                val jumpList = recentTracks.filter {
                    shownTracks.add(trackKey(it))
                }
                if (jumpList.isNotEmpty()) {
                    content.addView(sectionTitle("Jump back in"))
                    content.addView(
                        trackCardRow(jumpList, 148, jumpList, showProgress = true)
                    )
                    any = true
                }
                val heavyList = PlayHistory.topTracks(this@MainActivity, 12)
                    .filter { it.second >= 2 }
                    .map { it.first }
                    .filter { shownTracks.add(trackKey(it)) }
                if (heavyList.size >= 3) {
                    content.addView(sectionTitle("Heavy rotation"))
                    content.addView(trackCardRow(heavyList, 148, heavyList))
                    any = true
                }
                // Made for tonight (0.6.14): in the night hours,
                // a shelf of the tracks he actually plays AT
                // NIGHT — PlayHistory events carry timestamps,
                // so the shelf is filtered to night-hour plays,
                // newest first. Fewer than 3 real night plays =
                // no shelf; nothing is ever padded with filler.
                val hourNow = java.util.Calendar.getInstance()
                    .get(java.util.Calendar.HOUR_OF_DAY)
                if (hourNow >= 22 || hourNow < 5) {
                    val nightPicks = LinkedHashMap<String, Track>()
                    for ((t, ts) in PlayHistory.events(this@MainActivity)) {
                        val h = java.util.Calendar.getInstance().apply {
                            timeInMillis = ts
                        }.get(java.util.Calendar.HOUR_OF_DAY)
                        // Dedupe (0.6.15): a night track an
                        // earlier shelf already showed is not a
                        // candidate here either.
                        if ((h >= 22 || h < 5) && trackKey(t) !in shownTracks) {
                            nightPicks.putIfAbsent(trackKey(t), t)
                        }
                        if (nightPicks.size >= 10) break
                    }
                    if (nightPicks.size >= 3) {
                        val nightList = nightPicks.values.toList()
                        nightList.forEach { shownTracks.add(trackKey(it)) }
                        content.addView(sectionTitle("Made for tonight"))
                        content.addView(trackCardRow(nightList, 132, nightList))
                        any = true
                    }
                }
                // Everything in one (0.6.15): ONE rail mixing
                // albums and songs from his real play history —
                // album cards for albums with 2+ distinct tracks
                // in history, song cards for the rest, interleaved
                // by recency and deduped against every shelf
                // above. Fewer than 3 real entries = no rail:
                // thin history is shown honestly, never padded.
                val railEntries = unifiedRailEntries(shownTracks)
                if (railEntries.size >= 3) {
                    content.addView(sectionTitle("Everything in one"))
                    content.addView(unifiedRailRow(railEntries))
                    any = true
                }
                if (charts != null && charts.songs.isNotEmpty()) {
                    content.addView(sectionTitle("Trending"))
                    val top = charts.songs.take(12)
                    content.addView(trackCardRow(top, 132, top))
                    any = true
                } else if (mode == "audius" && audius != null && audius.isNotEmpty()) {
                    // Audius mode fires no charts call at all: the
                    // trending list it did fetch IS the shelf.
                    content.addView(sectionTitle("Trending"))
                    val top = audius.take(12)
                    content.addView(trackCardRow(top, 132, top))
                    any = true
                } else if (chartsErr != null) {
                    // A dead section says so plainly, never a
                    // silent hole and never the raw error
                    // (0.6.13: the exception goes to the log).
                    android.util.Log.e("Home", "charts failed: $chartsErr")
                    if (isOffline()) {
                        content.addView(offlineStateView { buildHome(warmRefresh = false) })
                    } else {
                        content.addView(sectionTitle("Trending"))
                        content.addView(errorLine("This section couldn't load right now."))
                    }
                    any = true
                }
                if (charts != null && charts.artists.isNotEmpty()) {
                    content.addView(sectionTitle("Top Artists"))
                    content.addView(artistCircleRow(charts.artists.take(10)))
                    any = true
                }
                // In YouTube Music mode the Audius section is the
                // fallback: it appears only when the charts failed
                // or came back empty. Audius/Both modes always show
                // it. Audius mode skips it: its Trending shelf above
                // already IS this list (there is no hero eating the
                // first entry anymore).
                val showAudiusSection = mode != "audius" && (mode != "youtube" ||
                    charts == null || charts.songs.isEmpty())
                if (showAudiusSection && audius != null && audius.isNotEmpty()) {
                    content.addView(sectionTitle("More trending"))
                    val rest = audius.take(12)
                    content.addView(trackCardRow(rest, 132, rest))
                    any = true
                }
                val homePinIds = PlaylistPins.ids(this@MainActivity).toHashSet()
                val myPlaylists = Playlists.all(this@MainActivity)
                    .sortedByDescending { it.id in homePinIds }
                if (myPlaylists.isNotEmpty()) {
                    content.addView(sectionTitle("Your playlists"))
                    content.addView(playlistCardRow(myPlaylists))
                    any = true
                }
                content.addView(sectionTitle("Smart features"))
                content.addView(vibePlaylistCard())
                any = true
                if (addMadeForYouSection(gen, mode)) any = true
                if (!any) {
                    if (isOffline()) {
                        content.addView(offlineStateView { buildHome(warmRefresh = false) })
                    } else {
                        content.addView(label("Nothing to play right now", 18f, Color.WHITE, boldTf))
                        content.addView(label("Trending tracks are unavailable right now.", 14f, white50))
                    }
                }
            }
        }
    }

    /** Home header greeting (0.6.14, rebuilt at Arz's word):
     *  time-aware buckets INCLUDING a night bucket after
     *  midnight (0.6.13 wished him "Good evening" at 12:41 AM),
     *  a POOL of lines per bucket instead of one fixed string,
     *  one pick per day — date-seeded, so the greeting is stable
     *  within a day and different tomorrow — and the name from
     *  his profile slotted in when he has set one ("Still up,
     *  Arz?" style), with name-free variants when he hasn't.
     *  The header beginScreen draws carries this in place of
     *  the old "Listen Now" title, avatar at the top-right. */
    private fun moodChipsRow(): View {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, dp(2))
        }
        val moods = listOf(
            "Chill" to "chill vibes",
            "Focus" to "focus beats",
            "Workout" to "workout hits",
            "Party" to "party hits",
            "Romance" to "romantic songs",
            "Drive" to "road trip songs"
        )
        moods.forEach { (chipLabel, query) ->
            row.addView(modeChip(chipLabel, false) {
                showSearch()
                applySearchQuery(query)
            })
        }
        scroll.addView(row)
        return scroll
    }

    private fun greetingTitle(): String {
        val cal = java.util.Calendar.getInstance()
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val name = Profile.displayName(this).trim()
            .split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotEmpty() }
        val named: List<String>
        val plain: List<String>
        when (hour) {
            in 5..11 -> {
                named = listOf(
                    "Good morning, %s", "Morning, %s",
                    "Rise and shine, %s", "Early tunes, %s"
                )
                plain = listOf(
                    "Good morning", "Morning", "Rise and shine", "Early tunes"
                )
            }
            in 12..16 -> {
                named = listOf(
                    "Good afternoon, %s", "Afternoon, %s",
                    "Midday break, %s", "Songs for the afternoon, %s"
                )
                plain = listOf(
                    "Good afternoon", "Afternoon",
                    "Midday break", "Songs for the afternoon"
                )
            }
            in 17..21 -> {
                named = listOf(
                    "Good evening, %s", "Evening, %s",
                    "Golden hour, %s", "Winding down, %s"
                )
                plain = listOf(
                    "Good evening", "Evening", "Golden hour", "Winding down"
                )
            }
            else -> {
                // 22:00-04:59: the night bucket.
                named = listOf(
                    "Still up, %s?", "Good night, %s",
                    "Night owl hours, %s", "Burning the midnight oil, %s?",
                    "The quiet hours, %s"
                )
                plain = listOf(
                    "Still up?", "Good night", "Night owl hours",
                    "Music for the quiet hours", "The quiet hours"
                )
            }
        }
        val pool = if (name != null) named else plain
        val seed = cal.get(java.util.Calendar.DAY_OF_YEAR) * 31 +
            cal.get(java.util.Calendar.YEAR)
        val pick = pool[Math.floorMod(seed, pool.size)]
        return if (name != null) pick.format(name) else pick
    }

    /** The greeting's quiet second line (0.6.15, Arz: "add
     *  small text underneath of that greeting"): same system
     *  as [greetingTitle] — a per-bucket pool, one pick per
     *  day, the profile name slotted in when set — with a
     *  different seed offset, so title and subtitle rotate on
     *  their own schedules instead of in lockstep. Rendered
     *  small and dim under the greeting; it supports the
     *  headline, never competes with it. */
    private fun greetingSubtitle(): String {
        val cal = java.util.Calendar.getInstance()
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val name = Profile.displayName(this).trim()
            .split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotEmpty() }
        val named: List<String>
        val plain: List<String>
        when (hour) {
            in 5..11 -> {
                named = listOf(
                    "Your morning rotation, %s", "Start the day loud, %s",
                    "First songs of the day, %s"
                )
                plain = listOf(
                    "Your morning rotation", "Start the day loud",
                    "First songs of the day"
                )
            }
            in 12..16 -> {
                named = listOf(
                    "Your afternoon soundtrack, %s", "The midday queue, %s",
                    "Songs to carry the day, %s"
                )
                plain = listOf(
                    "Your afternoon soundtrack", "The midday queue",
                    "Songs to carry the day"
                )
            }
            in 17..21 -> {
                named = listOf(
                    "Wind down with your favorites, %s",
                    "Golden hour, your sound, %s", "The evening rotation, %s"
                )
                plain = listOf(
                    "Wind down with your favorites",
                    "Golden hour, your sound", "The evening rotation"
                )
            }
            else -> {
                named = listOf(
                    "For the hours nobody sees, %s",
                    "Your midnight rotation, %s",
                    "Songs for the quiet hours, %s"
                )
                plain = listOf(
                    "For the hours nobody sees", "Your midnight rotation",
                    "Songs for the quiet hours"
                )
            }
        }
        val pool = if (name != null) named else plain
        val seed = cal.get(java.util.Calendar.DAY_OF_YEAR) * 31 +
            cal.get(java.util.Calendar.YEAR) + 101
        val pick = pool[Math.floorMod(seed, pool.size)]
        return if (name != null) pick.format(name) else pick
    }

    /** One quick-pick slot: exactly one of [track] / [playlist]. */
    private data class HomePick(val track: Track?, val playlist: Playlist?)

    /** Quick picks (Spotify-style home, 0.6.13): up to 8 slots
     *  filled in order — most recent distinct plays from
     *  PlayHistory, then Liked Songs, then his playlists, then
     *  downloaded tracks. All local stores (parsed-once caches),
     *  so this runs on the UI thread for free. Empty slots simply
     *  don't exist; a fresh install gets no grid at all. */
    private fun homeQuickPicks(): List<HomePick> {
        val picks = ArrayList<HomePick>()
        val seen = HashSet<String>()
        for ((t, _) in PlayHistory.events(this)) {
            if (picks.size >= 8) break
            if (seen.add(trackKey(t))) picks += HomePick(t, null)
        }
        if (picks.size < 8) {
            for (t in Favorites.liked(this)) {
                if (picks.size >= 8) break
                if (seen.add(trackKey(t))) picks += HomePick(t, null)
            }
        }
        if (picks.size < 8) {
            for (p in Playlists.all(this)) {
                if (picks.size >= 8) break
                picks += HomePick(null, p)
            }
        }
        if (picks.size < 8) {
            for (e in Downloads.entries(this)) {
                if (picks.size >= 8) break
                if (seen.add(trackKey(e.track))) picks += HomePick(e.track, null)
            }
        }
        return picks
    }

    /** The 2-column quick-pick grid: rows of two 56dp chips. */
    private fun quickPickGrid(picks: List<HomePick>): LinearLayout {
        val queueContext = picks.mapNotNull { it.track }
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val gridLp = LinearLayout.LayoutParams(-1, -2)
        gridLp.topMargin = dp(18)
        grid.layoutParams = gridLp
        picks.chunked(2).forEachIndexed { rowIdx, rowPicks ->
            val rowL = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val rowLp = LinearLayout.LayoutParams(-1, dp(56))
            if (rowIdx > 0) rowLp.topMargin = dp(8)
            rowL.layoutParams = rowLp
            rowPicks.forEachIndexed { colIdx, pick ->
                val chipLp = LinearLayout.LayoutParams(0, dp(56), 1f)
                if (colIdx == 1) chipLp.marginStart = dp(8)
                rowL.addView(quickPickChip(pick, queueContext), chipLp)
            }
            if (rowPicks.size == 1) {
                // Odd tail: an invisible twin keeps the last chip
                // at half width instead of stretching full-bleed.
                val spLp = LinearLayout.LayoutParams(0, dp(56), 1f)
                spLp.marginStart = dp(8)
                rowL.addView(View(this), spLp)
            }
            grid.addView(rowL)
        }
        return grid
    }

    /** One quick-pick chip: artwork flush left, title right, on a
     *  surface tile. A track chip plays in grid context; a
     *  playlist chip opens the playlist. */
    private fun quickPickChip(pick: HomePick, queueContext: List<Track>): LinearLayout {
        val track = pick.track
        val playlist = pick.playlist
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidBg(14f, surface)
            clipToOutline = true
            isClickable = true
        }
        val artSlot = FrameLayout(this)
        val artTrack = track ?: playlist?.tracks?.firstOrNull()
        if (artTrack != null) {
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            ArtworkLoader.load(artTrack.artworkLarge ?: artTrack.artworkSmall, img, artTrack.artworkSmall)
            artSlot.addView(img, FrameLayout.LayoutParams(-1, -1))
        } else {
            // Empty playlist: the tinted tile + library glyph,
            // same placeholder language as the playlist banner.
            artSlot.background = GradientDrawable().apply { setColor(surface2) }
            artSlot.addView(
                icon(R.drawable.ic_library, white50).apply {
                    setPadding(dp(7), dp(7), dp(7), dp(7))
                },
                FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
            )
        }
        chip.addView(artSlot, LinearLayout.LayoutParams(dp(56), dp(56)))
        chip.addView(
            cardTitle(track?.title ?: playlist?.name ?: "").apply {
                setPadding(dp(10), 0, dp(8), 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        if (track != null) {
            chip.setOnClickListener {
                setQueue(queueContext)
                play(track)
            }
        } else if (playlist != null) {
            chip.setOnClickListener { showPlaylist(playlist.id) }
        }
        MotionPress.attach(chip, primary = false) { springsOff() }
        return chip
    }

    /** The one Home card title (0.6.15): quick-pick chips and
     *  every shelf card clamp their titles through here — two
     *  lines, end-ellipsis, one typeface and size — so a long
     *  title is treated identically everywhere on Home instead
     *  of each surface hand-rolling its own clamp (the drift
     *  that left quick picks cutting titles the shelves showed
     *  in full). */
    private fun cardTitle(text: String): TextView =
        label(text, 14f, Color.WHITE, semiboldTf).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

    /** One entry in Home's unified rail (0.6.15): exactly one
     *  of [song] / [albumTracks] is set. [ts] is the newest play
     *  behind the entry — the rail sorts by it, so albums and
     *  songs interleave in true recency order. [albumRep] is the
     *  album group's newest track: it carries the album's name,
     *  id, artist and artwork. */
    private data class RailEntry(
        val ts: Long,
        val song: Track?,
        val albumTracks: List<Track>?,
        val albumRep: Track?
    )

    /** Builds the "Everything in one" rail from REAL play
     *  history: an album card for every album with at least two
     *  distinct tracks in history (grouped by the album id the
     *  source metadata carried — YTM rows and album pages stamp
     *  it since 0.6.15, so groups form from plays recorded from
     *  this build on; nothing is reconstructed or invented for
     *  older plays), plus song cards for distinct recent tracks.
     *  [claimed] holds the keys earlier Home shelves already
     *  showed: those tracks reappear neither as songs nor (via
     *  their group's representative) as albums, and the rail
     *  claims what it takes for any shelf rendered after it. */
    private fun unifiedRailEntries(claimed: MutableSet<String>): List<RailEntry> {
        val events = PlayHistory.events(this)
        if (events.isEmpty()) return emptyList()
        val groupTracks = LinkedHashMap<String, MutableList<Track>>()
        val groupSeen = HashMap<String, HashSet<String>>()
        val groupRep = HashMap<String, Track>()
        val groupTs = HashMap<String, Long>()
        for ((t, ts) in events) {
            val aid = t.albumId ?: continue
            if (t.album.isNullOrEmpty()) continue
            if (groupSeen.getOrPut(aid) { HashSet() }.add(trackKey(t))) {
                groupTracks.getOrPut(aid) { ArrayList() }.add(t)
            }
            if (!groupRep.containsKey(aid)) {
                // Events are newest-first: the first sighting is
                // the group's representative and its timestamp.
                groupRep[aid] = t
                groupTs[aid] = ts
            }
        }
        val entries = ArrayList<RailEntry>()
        val emittedAlbums = HashSet<String>()
        for ((aid, tracksInGroup) in groupTracks) {
            if (tracksInGroup.size < 2) continue
            val rep = groupRep[aid] ?: continue
            if (trackKey(rep) in claimed) continue
            emittedAlbums.add(aid)
            entries += RailEntry(groupTs[aid] ?: 0L, null, tracksInGroup, rep)
        }
        val seenSongs = HashSet<String>()
        for ((t, ts) in events) {
            if (!seenSongs.add(trackKey(t))) continue
            if (trackKey(t) in claimed) continue
            // A track whose album is on the rail rides behind
            // its album card instead of duplicating as a song.
            if (t.albumId != null && t.albumId in emittedAlbums) continue
            entries += RailEntry(ts, t, null, null)
        }
        entries.sortByDescending { it.ts }
        val out = entries.take(12)
        for (e in out) {
            e.song?.let { claimed.add(trackKey(it)) }
            e.albumRep?.let { claimed.add(trackKey(it)) }
        }
        return out
    }

    /** The unified rail's card row (0.6.15): song cards play in
     *  rail context; album cards open the album page. Geometry
     *  matches [trackCardRow] exactly — uniform square
     *  center-crop art, the shared [cardTitle] clamp — so the
     *  mixed rail reads as one shelf, not a second design. */
    private fun unifiedRailRow(entries: List<RailEntry>): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        // Queue context for the rail's songs: every track the
        // rail represents, in rail order — album members ride
        // along behind their card.
        val queueContext = ArrayList<Track>()
        entries.forEach { e ->
            e.song?.let { queueContext.add(it) }
            e.albumTracks?.let { queueContext.addAll(it) }
        }
        entries.forEach { e ->
            val song = e.song
            val rep = e.albumRep
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val boxLp = LinearLayout.LayoutParams(dp(132), -2)
            boxLp.marginEnd = dp(14)
            box.layoutParams = boxLp
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                roundedClip(this, 12)
            }
            val artTrack = song ?: rep
            ArtworkLoader.load(
                sizedArtwork(artTrack?.artworkLarge ?: artTrack?.artworkSmall, 540), img,
                artTrack?.artworkSmall, dp(132)
            )
            box.addView(img, LinearLayout.LayoutParams(dp(132), dp(132)))
            if (song != null) {
                box.addView(cardTitle(song.title).apply {
                    val lp = LinearLayout.LayoutParams(-1, -2)
                    lp.topMargin = dp(7)
                    layoutParams = lp
                })
                box.addView(label(song.artist, 12.5f, white50).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                box.setOnClickListener {
                    setQueue(queueContext)
                    play(song)
                }
            } else if (rep != null) {
                box.addView(cardTitle(rep.album ?: rep.title).apply {
                    val lp = LinearLayout.LayoutParams(-1, -2)
                    lp.topMargin = dp(7)
                    layoutParams = lp
                })
                box.addView(
                    label(
                        listOf("Album", rep.artist).filter { it.isNotEmpty() }
                            .joinToString(" · "),
                        12.5f, white50
                    ).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                box.setOnClickListener {
                    val aid = rep.albumId ?: return@setOnClickListener
                    showAlbum(
                        YtmAlbumRef(
                            aid, rep.album ?: rep.title, rep.artist,
                            rep.artistId, null,
                            rep.artworkSmall, rep.artworkLarge
                        )
                    )
                }
            }
            MotionPress.attach(box, primary = false) { springsOff() }
            row.addView(box)
        }
        scroll.addView(row)
        return scroll
    }

    /** Horizontal card shelf for tracks (Spotify-style home,
     *  0.6.13): square art, title, artist — the card twin of
     *  albumCardRow. Tapping a card plays it in shelf context. */
    private fun trackCardRow(
        items: List<Track>, cardDp: Int, queueContext: List<Track>,
        showProgress: Boolean = false
    ): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        items.forEach { item ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener {
                    setQueue(queueContext)
                    play(item)
                }
            }
            val boxLp = LinearLayout.LayoutParams(dp(cardDp), -2)
            boxLp.marginEnd = dp(14)
            box.layoutParams = boxLp
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                roundedClip(this, 12)
            }
            ArtworkLoader.load(item.artworkLarge ?: item.artworkSmall, img, item.artworkSmall)
            if (showProgress) {
                // Jump back in (0.6.14): the art wears a resume
                // ring when ListenProgress has a real position
                // for this track; tracks never left mid-way get
                // no ring, not a fake empty one.
                val frame = FrameLayout(this)
                frame.addView(img, FrameLayout.LayoutParams(-1, -1))
                val frac = ListenProgress.fraction(this@MainActivity, item)
                if (frac > 0.02f) {
                    val ring = ProgressRingView(this@MainActivity).apply {
                        fraction = frac
                        contentDescription = "Previously played partway"
                    }
                    val rLp = FrameLayout.LayoutParams(
                        dp(26), dp(26), Gravity.BOTTOM or Gravity.END
                    )
                    rLp.setMargins(0, 0, dp(6), dp(6))
                    frame.addView(ring, rLp)
                }
                box.addView(frame, LinearLayout.LayoutParams(dp(cardDp), dp(cardDp)))
            } else {
                box.addView(img, LinearLayout.LayoutParams(dp(cardDp), dp(cardDp)))
            }
            box.addView(cardTitle(item.title).apply {
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(7)
                layoutParams = lp
            })
            box.addView(label(item.artist, 12.5f, white50).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            MotionPress.attach(box, primary = false) { springsOff() }
            row.addView(box)
        }
        scroll.addView(row)
        return scroll
    }

    /** "Your playlists" shelf (0.6.13): cards whose art is a 2x2
     *  mosaic of the playlist's first four tracks — the playlist
     *  page banner's art language at shelf size. A lone track
     *  fills the frame; an empty playlist gets the glyph tile. */
    private fun playlistCardRow(playlists: List<Playlist>): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        playlists.forEach { p ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener { showPlaylist(p.id) }
            }
            val boxLp = LinearLayout.LayoutParams(dp(132), -2)
            boxLp.marginEnd = dp(14)
            box.layoutParams = boxLp
            val frame = FrameLayout(this)
            roundedClip(frame, 10)
            val mosaicTracks = p.tracks.take(4)
            if (p.cover != null) {
                val img = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }
                ArtworkLoader.load(p.cover, img)
                frame.addView(img, FrameLayout.LayoutParams(-1, -1))
            } else if (mosaicTracks.isEmpty()) {
                frame.addView(
                    icon(R.drawable.ic_library, white50).apply {
                        setPadding(dp(16), dp(16), dp(16), dp(16))
                    },
                    FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER)
                )
            } else if (mosaicTracks.size == 1) {
                val img = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }
                ArtworkLoader.load(
                    mosaicTracks[0].artworkLarge ?: mosaicTracks[0].artworkSmall, img,
                    mosaicTracks[0].artworkSmall
                )
                frame.addView(img, FrameLayout.LayoutParams(-1, -1))
            } else {
                val grid = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                }
                for (r in 0 until 2) {
                    val rowL = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    for (col in 0 until 2) {
                        val t = mosaicTracks[(r * 2 + col) % mosaicTracks.size]
                        val cell = ImageView(this).apply {
                            scaleType = ImageView.ScaleType.CENTER_CROP
                        }
                        ArtworkLoader.load(t.artworkLarge ?: t.artworkSmall, cell, t.artworkSmall)
                        rowL.addView(cell, LinearLayout.LayoutParams(0, -1, 1f))
                    }
                    grid.addView(rowL, LinearLayout.LayoutParams(-1, 0, 1f))
                }
                frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
            }
            box.addView(frame, LinearLayout.LayoutParams(dp(132), dp(132)))
            box.addView(cardTitle(p.name).apply {
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(7)
                layoutParams = lp
            })
            box.addView(label("${p.tracks.size} tracks", 12.5f, white50))
            MotionPress.attach(box, primary = false) { springsOff() }
            row.addView(box)
        }
        scroll.addView(row)
        return scroll
    }

    /** Made for You: an on-device mix — radio seeded by his
     *  most-played track from the primary source, labeled as
     *  generated here. No seed (nothing played yet, or the
     *  single-source mode that skips the charts backend) → the
     *  section simply doesn't exist. Returns true when the
     *  section was added. Unchanged from the pre-redesign home;
     *  it just renders last now. */
    private fun addMadeForYouSection(gen: Int, mode: String): Boolean {
        if (mode == "audius") return false
        val seed = PlayHistory.topTracks(this, 20)
            .firstOrNull { it.first.source == SOURCE_YOUTUBE }?.first
            ?: return false
        content.addView(sectionTitle("Made for You"))
        val mixBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        skelRows(mixBox, 3)
        content.addView(mixBox)
        homeMixPending = true
        executor.execute {
            var mix: List<Track>? = null
            var mixErr: String? = null
            try {
                mix = YtmApi.radio(seed.id)
            } catch (t: Throwable) {
                mixErr = shortErr(t)
            }
            runOnUiThread {
                if (gen != generation) return@runOnUiThread
                homeMixPending = false
                mixBox.removeAllViews()
                val m = mix
                if (m == null || m.isEmpty()) {
                    android.util.Log.e(
                        "Home", "mix failed: ${mixErr ?: "empty radio"}"
                    )
                    mixBox.addView(
                        statusLine("Mix unavailable right now.")
                    )
                } else {
                    mixBox.addView(
                        statusLine(
                            "Generated on this device · radio from “${seed.title}” by ${seed.artist}"
                        )
                    )
                    addRows(
                        m.take(15), mixBox,
                        withHairlines = true, queueContext = m
                    )
                }
            }
        }
        return true
    }

    private fun vibePlaylistCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidBg(16f, surface)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            contentDescription = "Vibe playlist"
            setOnClickListener { showVibePlaylist() }
        }
        val disc = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)))
                shape = GradientDrawable.OVAL
            }
        }
        disc.addView(
            icon(R.drawable.ic_sparkle, accent),
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        )
        card.addView(disc, LinearLayout.LayoutParams(dp(48), dp(48)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
        }
        text.addView(label("Vibe playlist", 16.5f, Color.WHITE, semiboldTf))
        text.addView(
            label(
                if (GeminiStore.hasKey(this)) {
                    "Describe a mood and Gemini builds the playlist"
                } else {
                    "Add your Gemini key to build playlists from a mood"
                },
                13.5f, white50
            )
        )
        card.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(label("›", 22f, white50))
        MotionPress.attach(card, primary = false) { springsOff() }
        return card
    }

    private fun showGeminiKeyDialog() {
        val hasKey = GeminiStore.hasKey(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(24), dp(4))
        }
        box.addView(
            label(
                "Vibe playlists, lyrics insight and smart picks use your own Gemini key from Google AI Studio. " +
                    "Lyrics transliteration works offline without a key. " +
                    "The key is encrypted and stored only on this device, and sent only to Google when a feature runs.",
                13.5f, white50
            )
        )
        val input = EditText(this).apply {
            hint = if (hasKey) "Paste a new key to replace the saved one" else "Paste your Gemini key"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            typeface = regularTf
            setTextSize(15.5f)
            background = solidBg(10f, surface2)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(200))
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val inputLp = LinearLayout.LayoutParams(-1, -2)
        inputLp.topMargin = dp(14)
        inputLp.bottomMargin = dp(8)
        box.addView(input, inputLp)
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("Gemini API key")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
        if (hasKey) {
            builder.setNeutralButton("Remove") { _, _ ->
                GeminiStore.clearKey(this)
                retainedRoots.remove("Home")
                Toast.makeText(this, "Gemini key removed", Toast.LENGTH_SHORT).show()
                showSettings()
            }
        }
        val dialog = builder.create()
        dialog.setOnDismissListener { input.setText("") }
        dialog.show()
        glassifyDialog(dialog)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val key = input.text?.toString()?.trim().orEmpty()
            if (key.isEmpty()) {
                Toast.makeText(this, "Paste your Gemini key first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!GeminiStore.setKey(this, key)) {
                Toast.makeText(
                    this, "Couldn't save the key on this device", Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            retainedRoots.remove("Home")
            dialog.dismiss()
            Toast.makeText(this, "Gemini key saved", Toast.LENGTH_SHORT).show()
            showSettings()
        }
    }

    private fun showPresenceFieldDialog(
        title: String,
        initial: String,
        secret: Boolean,
        onSave: (String) -> Unit
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(24), dp(4))
        }
        val input = EditText(this).apply {
            setText(initial)
            hint = if (secret) "Paste the bridge token" else "http://your-laptop.local:8799"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            typeface = regularTf
            setTextSize(15.5f)
            background = solidBg(10f, surface2)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
            filters = arrayOf(InputFilter.LengthFilter(300))
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        box.addView(input)
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnDismissListener { input.setText("") }
        dialog.show()
        glassifyDialog(dialog)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            onSave(input.text?.toString()?.trim().orEmpty())
            dialog.dismiss()
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            showSettings()
        }
    }

    private fun geminiErrorCopy(result: GeminiResult<*>): String = when (result) {
        is GeminiResult.RateLimited ->
            "Gemini is rate limiting your key right now. Wait a minute and try again."
        is GeminiResult.Network ->
            "Couldn't reach Gemini. Check your connection and try again."
        else ->
            "Gemini sent back something we couldn't use. Try again, or check your key in Settings."
    }

    private fun normalizeSongMatch(raw: String): String =
        raw.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ").trim()

    private fun bestSongMatch(title: String, artist: String, candidates: List<Track>): Track? {
        val pickTitle = normalizeSongMatch(title)
        val pickArtist = normalizeSongMatch(artist)
        if (pickTitle.isEmpty()) return null
        val pickTokens = pickTitle.split(" ").filter { it.isNotEmpty() }.toSet()
        val penaltyWords = listOf(
            "karaoke", "instrumental", "cover", "tribute",
            "sped up", "slowed", "nightcore", "remix"
        )
        var best: Track? = null
        var bestScore = Int.MIN_VALUE
        for (candidate in candidates) {
            val candTitle = normalizeSongMatch(candidate.title)
            val candArtist = normalizeSongMatch(candidate.artist)
            if (candTitle.isEmpty()) continue
            val candTokens = candTitle.split(" ").filter { it.isNotEmpty() }.toSet()
            val overlap = pickTokens.count { it in candTokens }
            val contained = " $candTitle ".contains(" $pickTitle ") ||
                " $pickTitle ".contains(" $candTitle ")
            val titleMatches = candTitle == pickTitle || contained ||
                (pickTokens.size == 1 && overlap == 1) ||
                (pickTokens.size >= 2 && overlap * 2 >= pickTokens.size)
            if (!titleMatches) continue
            var score = 0
            if (candTitle == pickTitle) score += 6
            else if (contained) score += 4
            score += overlap * 3 / pickTokens.size.coerceAtLeast(1)
            if (pickArtist.isNotEmpty() && candArtist.isNotEmpty()) {
                if (candArtist.contains(pickArtist) || pickArtist.contains(candArtist)) {
                    score += 3
                } else {
                    val artistTokens = pickArtist.split(" ").filter { it.isNotEmpty() }
                    if (artistTokens.any { it.length > 2 && candArtist.contains(it) }) score += 1
                }
            }
            for (word in penaltyWords) {
                if (" $candTitle ".contains(" $word ") &&
                    !" $pickTitle ".contains(" $word ")
                ) {
                    score -= 2
                }
            }
            if (candidate.duration in 1..44 || candidate.duration > 900) score -= 2
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    private fun resolveSongPicks(
        picks: List<Pair<String, String>>
    ): List<Pair<Int, Track>> {
        val futures = picks.mapIndexed { index, pick ->
            try {
                fetchPool.submit(java.util.concurrent.Callable<Pair<Int, Track>?> {
                    try {
                        val found = YoutubeSource.searchSongs("${pick.first} ${pick.second}", 5)
                        bestSongMatch(pick.first, pick.second, found.tracks)
                            ?.let { index to it }
                    } catch (_: Throwable) {
                        null
                    }
                })
            } catch (_: Throwable) {
                null
            }
        }
        val seen = HashSet<String>()
        val resolved = ArrayList<Pair<Int, Track>>()
        for (future in futures) {
            val hit = try {
                future?.get(45, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            } ?: continue
            if (seen.add(trackKey(hit.second))) resolved.add(hit)
        }
        return resolved
    }

    private fun showVibePlaylist() {
        pushNav("vibe") { showVibePlaylist() }
        generation++
        val gen = generation
        beginScreen("Vibe playlist", showAvatar = false)
        content.addView(
            label(
                "Describe a mood, a place, a memory. Gemini picks the songs.",
                14f, white50
            ).apply {
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(6)
                layoutParams = lp
            }
        )
        val input = EditText(this).apply {
            hint = "Rainy night drive, old Bollywood, lofi focus..."
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            typeface = regularTf
            setTextSize(16f)
            background = solidBg(14f, surface2)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(200))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val inputLp = LinearLayout.LayoutParams(-1, -2)
        inputLp.topMargin = dp(16)
        content.addView(input, inputLp)
        lateinit var generateBtn: TextView
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var token = 0
        var savedPlaylistId: String? = null
        var generateRef: (String) -> Unit = {}

        fun setBusy(busy: Boolean) {
            input.isEnabled = !busy
            generateBtn.isClickable = !busy
            generateBtn.alpha = if (busy) 0.5f else 1f
            generateBtn.text = if (busy) "Building..." else "Generate playlist"
        }

        fun renderSetup() {
            clearSkeletons()
            resultsBox.removeAllViews()
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = solidBg(16f, surface)
                setPadding(dp(18), dp(18), dp(18), dp(18))
            }
            val cardLp = LinearLayout.LayoutParams(-1, -2)
            cardLp.topMargin = dp(20)
            card.layoutParams = cardLp
            card.addView(icon(R.drawable.ic_sparkle, accent), LinearLayout.LayoutParams(dp(28), dp(28)))
            val title = label("Add your Gemini key", 17f, Color.WHITE, semiboldTf)
            val titleLp = LinearLayout.LayoutParams(-1, -2)
            titleLp.topMargin = dp(10)
            card.addView(title, titleLp)
            card.addView(
                label(
                    "Vibe playlists run on your own Gemini key. It is stored only on this device.",
                    14f, white50
                )
            )
            val openBtn = pillButton("Open Settings", filled = true) {
                setActiveTab("Settings")
                showSettings()
            }
            val openLp = LinearLayout.LayoutParams(dp(168), dp(46))
            openLp.topMargin = dp(14)
            card.addView(openBtn, openLp)
            resultsBox.addView(card)
        }

        fun renderIdle() {
            clearSkeletons()
            resultsBox.removeAllViews()
            val scroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(16), 0, dp(2))
            }
            val examples = listOf(
                "Rainy evening in Dhaka",
                "Gym PR energy",
                "90s Bollywood romance",
                "Focus, no lyrics",
                "Late night drive"
            )
            for (example in examples) {
                row.addView(modeChip(example, false) {
                    input.setText(example)
                    input.setSelection(example.length)
                })
            }
            scroll.addView(row)
            resultsBox.addView(scroll)
        }

        fun renderError(copy: String, vibe: String) {
            clearSkeletons()
            resultsBox.removeAllViews()
            val msg = label(copy, 15f, white75)
            val msgLp = LinearLayout.LayoutParams(-1, -2)
            msgLp.topMargin = dp(22)
            resultsBox.addView(msg, msgLp)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val rowLp = LinearLayout.LayoutParams(-2, -2)
            rowLp.topMargin = dp(16)
            row.layoutParams = rowLp
            row.addView(retryButton { generateRef(vibe) })
            resultsBox.addView(row)
        }

        fun renderResults(name: String, tracks: List<Track>, unresolved: Int) {
            clearSkeletons()
            resultsBox.removeAllViews()
            val title = label(name, 22f, Color.WHITE, boldTf)
            val titleLp = LinearLayout.LayoutParams(-1, -2)
            titleLp.topMargin = dp(24)
            resultsBox.addView(title, titleLp)
            resultsBox.addView(
                label("${tracks.size} tracks · built by Gemini from your vibe", 13f, white50)
            )
            if (unresolved > 0) {
                resultsBox.addView(
                    statusLine(
                        if (unresolved == 1) {
                            "Couldn't find 1 of the suggested tracks."
                        } else {
                            "Couldn't find $unresolved of the suggested tracks."
                        }
                    )
                )
            }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val actionsLp = LinearLayout.LayoutParams(-1, -2)
            actionsLp.topMargin = dp(16)
            actionsLp.bottomMargin = dp(8)
            actions.layoutParams = actionsLp
            val playAll = pillButton("Play all", filled = true) {
                setPlayContext("Vibe playlist", name)
                setQueue(tracks)
                play(tracks.first())
            }
            actions.addView(playAll, LinearLayout.LayoutParams(0, dp(48), 1f))
            val saveBtn = pillButton("Save playlist", filled = false) {
                val existing = savedPlaylistId
                if (existing != null) {
                    showPlaylist(existing)
                } else {
                    val playlist = Playlists.create(this@MainActivity, name)
                    Playlists.setTracks(this@MainActivity, playlist.id, tracks)
                    savedPlaylistId = playlist.id
                    refreshLibraryAfterMutation()
                    Toast.makeText(
                        this@MainActivity, "Saved to your playlists", Toast.LENGTH_SHORT
                    ).show()
                    showPlaylist(playlist.id)
                }
            }
            val saveLp = LinearLayout.LayoutParams(0, dp(48), 1f)
            saveLp.marginStart = dp(12)
            actions.addView(saveBtn, saveLp)
            resultsBox.addView(actions)
            addRowsChunked(
                tracks, resultsBox,
                queueContext = tracks,
                contextLabel = "Vibe playlist" to name,
                alive = { gen == generation }
            )
        }

        generateRef = generate@{ vibe ->
            if (!GeminiStore.hasKey(this)) {
                renderSetup()
                return@generate
            }
            savedPlaylistId = null
            val myToken = ++token
            setBusy(true)
            clearSkeletons()
            resultsBox.removeAllViews()
            val status = label("Asking Gemini for songs...", 14f, white50)
            val statusLp = LinearLayout.LayoutParams(-1, -2)
            statusLp.topMargin = dp(22)
            statusLp.bottomMargin = dp(8)
            resultsBox.addView(status, statusLp)
            skelRows(resultsBox, 5)
            geminiExecutor.execute {
                val result = Gemini.vibePlaylist(this@MainActivity, vibe)
                var resolved: List<Track> = emptyList()
                var unresolved = 0
                if (result is GeminiResult.Ok) {
                    val picks = result.value.tracks.map { it.title to it.artist }
                    resolved = resolveSongPicks(picks).map { it.second }
                    unresolved = picks.size - resolved.size
                }
                runOnUiThread {
                    if (gen != generation || myToken != token) return@runOnUiThread
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false)
                    when (result) {
                        is GeminiResult.Ok -> {
                            if (resolved.isEmpty()) {
                                renderError(
                                    "Gemini suggested songs, but none of them could be found. Try a different vibe.",
                                    vibe
                                )
                            } else {
                                val name = result.value.name.ifEmpty { vibe.take(40) }
                                renderResults(name, resolved, unresolved)
                            }
                        }
                        is GeminiResult.NoKey -> renderSetup()
                        else -> renderError(geminiErrorCopy(result), vibe)
                    }
                }
            }
        }

        generateBtn = pillButton("Generate playlist", filled = true) {
            val vibe = input.text?.toString()?.trim().orEmpty()
            if (vibe.isEmpty()) {
                Toast.makeText(this, "Describe the vibe first", Toast.LENGTH_SHORT).show()
            } else {
                generateRef(vibe)
            }
        }
        val generateLp = LinearLayout.LayoutParams(-1, dp(50))
        generateLp.topMargin = dp(12)
        content.addView(generateBtn, generateLp)
        content.addView(resultsBox)
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val vibe = input.text?.toString()?.trim().orEmpty()
                if (vibe.isNotEmpty()) generateRef(vibe)
                true
            } else {
                false
            }
        }
        if (GeminiStore.hasKey(this)) {
            renderIdle()
        } else {
            input.isEnabled = false
            input.alpha = 0.5f
            generateBtn.isClickable = false
            generateBtn.alpha = 0.5f
            renderSetup()
        }
    }

    private fun smartSuggestionsOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Smart suggestions", false)

    private fun likedArtistsSnapshot(): List<String> {
        val artists = LinkedHashSet<String>()
        Favorites.liked(this).forEach { track ->
            val artist = track.artist.trim()
            if (artist.isNotEmpty()) artists.add(artist)
        }
        PlayHistory.topArtists(this, 10).forEach { artists.add(it.first) }
        return artists.take(10)
    }

    private fun fetchSmartPicks() {
        val seed = current ?: run {
            Toast.makeText(this, "Play something first", Toast.LENGTH_SHORT).show()
            return
        }
        if (geminiSmartBusy) {
            Toast.makeText(this, "Smart picks are already on the way", Toast.LENGTH_SHORT).show()
            return
        }
        if (!GeminiStore.hasKey(this)) {
            smartPicks = emptyList()
            smartPicksLoading = false
            smartPicksForKey = trackKey(seed)
            smartPicksNote = "Add your Gemini key in Settings to use smart picks."
            smartPicksNoteAction = "Open Settings"
            showQueue()
            return
        }
        val myToken = ++smartPicksToken
        geminiSmartBusy = true
        smartPicksLoading = true
        smartPicks = emptyList()
        smartPicksNote = null
        smartPicksNoteAction = null
        smartPicksForKey = trackKey(seed)
        showQueue()
        val recent = ArrayList(recentTracks)
        geminiExecutor.execute {
            val result = Gemini.smartNext(
                this@MainActivity, seed, recent, likedArtistsSnapshot()
            )
            var resolved: List<Pair<Track, String>> = emptyList()
            if (result is GeminiResult.Ok) {
                val picks = result.value.map { it.title to it.artist }
                resolved = resolveSongPicks(picks).map { hit ->
                    hit.second to result.value[hit.first].reason
                }
            }
            runOnUiThread {
                geminiSmartBusy = false
                if (myToken != smartPicksToken) return@runOnUiThread
                if (isFinishing || isDestroyed) return@runOnUiThread
                smartPicksLoading = false
                if (current?.let { trackKey(it) } != trackKey(seed)) {
                    smartPicks = emptyList()
                    smartPicksNote = null
                    smartPicksNoteAction = null
                    smartPicksForKey = null
                } else when (result) {
                    is GeminiResult.Ok -> {
                        val inQueue = queue.map { trackKey(it) }.toHashSet()
                        val fresh = resolved.filter { trackKey(it.first) !in inQueue }
                        if (fresh.isEmpty()) {
                            smartPicks = emptyList()
                            smartPicksNote = "Couldn't find those songs. Try again."
                            smartPicksNoteAction = "Retry"
                        } else {
                            smartPicks = fresh
                            smartPicksNote = null
                            smartPicksNoteAction = null
                        }
                    }
                    is GeminiResult.NoKey -> {
                        smartPicks = emptyList()
                        smartPicksNote = "Add your Gemini key in Settings to use smart picks."
                        smartPicksNoteAction = "Open Settings"
                    }
                    else -> {
                        smartPicks = emptyList()
                        smartPicksNote = geminiErrorCopy(result)
                        smartPicksNoteAction = "Retry"
                    }
                }
                if (::queueOverlay.isInitialized &&
                    queueOverlay.visibility == View.VISIBLE
                ) {
                    showQueue()
                }
            }
        }
    }

    private fun maybeGeminiSmartTopUp(seed: Track, force: Boolean = false) {
        if (!smartSuggestionsOn() || geminiSmartBusy || smartShuffleOn()) return
        if (!GeminiStore.hasKey(this)) return
        val pos = currentOrderPos()
        if (pos < 0) return
        if (playOrder.size - pos - 1 >= 2) return
        val now = System.currentTimeMillis()
        val seedKey = trackKey(seed)
        if (!force && seedKey == lastGeminiAutoSeedKey && now - lastGeminiAutoMs < 600_000L) return
        if (!force && now - lastGeminiAutoMs < 30_000L) return
        lastGeminiAutoMs = now
        lastGeminiAutoSeedKey = seedKey
        geminiSmartBusy = true
        val token = playToken
        val recent = ArrayList(recentTracks)
        geminiExecutor.execute {
            val result = Gemini.smartNext(
                this@MainActivity, seed, recent, likedArtistsSnapshot()
            )
            var resolved: List<Track> = emptyList()
            if (result is GeminiResult.Ok) {
                val picks = result.value.map { it.title to it.artist }
                resolved = resolveSongPicks(picks).map { it.second }
            }
            runOnUiThread {
                geminiSmartBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (token != playToken ||
                    current?.let { trackKey(it) } != seedKey
                ) {
                    current?.let { maybeGeminiSmartTopUp(it, force = true) }
                    return@runOnUiThread
                }
                if (!smartSuggestionsOn() || result !is GeminiResult.Ok) {
                    return@runOnUiThread
                }
                val inQueue = queue.map { trackKey(it) }.toHashSet()
                val fresh = resolved.filter { trackKey(it) !in inQueue }.take(5)
                if (fresh.isEmpty()) return@runOnUiThread
                val startIdx = queue.size
                queue = queue + fresh
                val newOrder = playOrder.toMutableList()
                fresh.indices.forEach { newOrder.add(startIdx + it) }
                playOrder = newOrder
                fresh.forEach { smartPickKeys.add(trackKey(it)) }
                if (::queueOverlay.isInitialized &&
                    queueOverlay.visibility == View.VISIBLE
                ) {
                    showQueue()
                }
            }
        }
    }

    private fun addSmartPick(track: Track) {
        smartPickKeys.add(trackKey(track))
        smartPicks = smartPicks.filterNot { trackKey(it.first) == trackKey(track) }
        appendToQueue(track)
        showQueue()
    }

    private fun addAllSmartPicks() {
        val picks = smartPicks
        if (picks.isEmpty()) return
        smartPicks = emptyList()
        picks.forEach { pick ->
            smartPickKeys.add(trackKey(pick.first))
            appendToQueue(pick.first, announce = false)
        }
        Toast.makeText(this, "Added ${picks.size} to queue", Toast.LENGTH_SHORT).show()
        showQueue()
    }

    // ---------------------------------------------------------------- search

    // ------------------------------------------------------------ search history (0.6.17)

    /** The last 10 submitted search queries, newest first, in the
     *  activity preferences. On-device only: the list is never
     *  transmitted anywhere. (The suggestions fetch sends the
     *  CURRENT partial query to YouTube Music, which is how
     *  autocomplete works; the stored history never leaves.) */
    private fun loadSearchHistory(): List<String> {
        val raw = getPreferences(MODE_PRIVATE)
            .getString("search_history_v1", "") ?: ""
        return raw.split('\n').map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun storeSearchHistory(list: List<String>) {
        getPreferences(MODE_PRIVATE).edit()
            .putString("search_history_v1", list.joinToString("\n"))
            .apply()
    }

    private fun saveSearchQuery(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        val next = (listOf(query) + loadSearchHistory()
            .filter { !it.equals(query, ignoreCase = true) }).take(10)
        storeSearchHistory(next)
    }

    private fun removeSearchQuery(q: String) {
        storeSearchHistory(
            loadSearchHistory()
                .filter { !it.equals(q, ignoreCase = true) }
        )
    }

    private fun showSearch() {
        navRoot("tab:search") { showSearch() }
        // Retention (0.6.1): query text + results survive the tab
        // switch — the retained tree IS the search screen.
        if (restoreRoot("Search")) return
        searchEpoch++
        val gen = ++generation
        beginScreen("Search", showAvatar = true)
        displayedRootTab = "Search"
        categoryArtViews.clear()

        lateinit var resultsBox: LinearLayout
        lateinit var browseBox: LinearLayout
        lateinit var suggestBox: LinearLayout
        lateinit var historyBox: LinearLayout
        lateinit var input: EditText

        // This search's skeleton blocks, tracked SEPARATELY
        // (0.6.13 audit fix): skelBlock registers into the
        // activity-wide list, and a search's blocks used to stay
        // registered after its results rendered (or the search
        // was cleared) — the shared pulse animator kept writing
        // alpha into detached views from every past search.
        var searchSkeletons: List<View> = emptyList()
        fun dropSearchSkeletons() {
            if (searchSkeletons.isNotEmpty()) {
                skeletonViews.removeAll(searchSkeletons)
                searchSkeletons = emptyList()
            }
        }

        // ---- Suggestions + history wiring (0.6.17) ----
        val suggestHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var suggestGen = 0
        var suggestPending: Runnable? = null

        fun cancelSuggestions() {
            suggestGen++
            suggestPending?.let { suggestHandler.removeCallbacks(it) }
            suggestPending = null
        }

        fun renderSearchHistory() {
            
            historyBox.removeAllViews()
            val history = loadSearchHistory()
            if (history.isEmpty()) {
                historyBox.visibility = View.GONE
                return
            }
            historyBox.visibility = View.VISIBLE
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(24)
                lp.bottomMargin = dp(6)
                layoutParams = lp
                addView(
                    label("Recent Searches", 22f, Color.WHITE, semiboldTf),
                    LinearLayout.LayoutParams(0, -2, 1f)
                )
                addView(label("Clear all", 13.5f, white55, mediumTf).apply {
                    isClickable = true
                    setPadding(dp(8), dp(4), dp(0), dp(4))
                    setOnClickListener {
                        storeSearchHistory(emptyList())
                        renderSearchHistory()
                    }
                })
            }
            historyBox.addView(header)
            history.forEach { q ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(dp(4), dp(10), dp(0), dp(10))
                    addView(
                        icon(R.drawable.ic_search, white50),
                        LinearLayout.LayoutParams(dp(16), dp(16))
                    )
                    addView(label(q, 15.5f, Color.WHITE).apply {
                        setPadding(dp(12), 0, 0, 0)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label("✕", 14f, white50).apply {
                        gravity = Gravity.CENTER
                        isClickable = true
                        contentDescription = "Remove from search history"
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        setOnClickListener {
                            removeSearchQuery(q)
                            renderSearchHistory()
                        }
                    }, LinearLayout.LayoutParams(-2, -2))
                    setOnClickListener { applySearchQuery(q) }
                }
                historyBox.addView(row)
            }
        }

        fun renderSuggestions(typed: String, fetched: List<String>) {
            val t = typed.trim()
            if (t.isEmpty()) {
                suggestBox.visibility = View.GONE
                return
            }
            // The user's own matching searches pin to the top;
            // fetched suggestions follow, deduped against them.
            val historyMatches = loadSearchHistory().filter {
                it.contains(t, ignoreCase = true) &&
                    !it.equals(t, ignoreCase = true)
            }
            val rows = (historyMatches + fetched.filter { f ->
                historyMatches.none { it.equals(f, ignoreCase = true) } &&
                    !f.equals(t, ignoreCase = true)
            }).take(8)
            suggestBox.removeAllViews()
            if (rows.isEmpty()) {
                suggestBox.visibility = View.GONE
                return
            }
            rows.forEach { q ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(dp(4), dp(11), dp(4), dp(11))
                    addView(
                        icon(R.drawable.ic_search, white50),
                        LinearLayout.LayoutParams(dp(16), dp(16))
                    )
                    addView(label(q, 15.5f, Color.WHITE).apply {
                        setPadding(dp(12), 0, 0, 0)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    setOnClickListener { applySearchQuery(q) }
                }
                suggestBox.addView(row)
            }
            suggestBox.visibility = View.VISIBLE
        }

        fun onQueryTyped(text: String) {
            val t = text.trim()
            cancelSuggestions()
            if (t.isEmpty()) {
                suggestBox.visibility = View.GONE
                if (resultsBox.visibility != View.VISIBLE) {
                    browseBox.visibility = View.VISIBLE
                }
                return
            }
            // Typing takes the screen: browse and any previous
            // results step aside (their trees are retained, nothing
            // is lost) and the suggestion list owns the space.
            browseBox.visibility = View.GONE
            resultsBox.visibility = View.GONE
            // History matches render instantly; the network list
            // merges in when it lands, if the field still holds
            // the same text. Any failure just leaves the history
            // list standing — no error state for a keystroke aid.
            renderSuggestions(t, emptyList())
            if (sourceMode() == "audius") return
            val gen = suggestGen
            val r = Runnable {
                executor.execute {
                    val fetched = try {
                        YtmApi.suggestions(t)
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    runOnUiThread {
                        if (gen != suggestGen || isFinishing || isDestroyed) {
                            return@runOnUiThread
                        }
                        if (input.text?.toString()?.trim() != t) {
                            return@runOnUiThread
                        }
                        renderSuggestions(t, fetched)
                    }
                }
            }
            suggestPending = r
            suggestHandler.postDelayed(r, 250)
        }

        fun runSearch(query: String) {
            val q = query.trim()
            if (q.isEmpty()) return
            YoutubeSource.videoIdFromText(q)?.let { openLinkVideo(it); return }
            lastSearchQuery = q
            // 0.6.17: a submitted query joins the on-device
            // history, and submitting always closes the
            // suggestions panel and kills any in-flight fetch.
            saveSearchQuery(q)
            cancelSuggestions()
            suggestBox.visibility = View.GONE
            renderSearchHistory()
            searchInFlight = true
            val myEpoch = searchEpoch
            browseBox.visibility = View.GONE
            resultsBox.visibility = View.VISIBLE
            resultsBox.removeAllViews()
            resultsBox.addView(sectionTitle("Results for \"$q\""))
            // Skeleton mirrors the results layout (0.6.1): a hero
            // block where the Top result card lands, then rows.
            dropSearchSkeletons()
            val skelBefore = skeletonViews.size
            val heroSkel = skelBlock(100, 14)
            (heroSkel.layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(16)
            resultsBox.addView(heroSkel)
            skelRows(resultsBox, 5)
            searchSkeletons = skeletonViews.subList(skelBefore, skeletonViews.size).toList()
            val mode = sourceMode()
            executor.execute {
                // 0.6.3 (audit S5): the five source calls are
                // independent, but they used to run STRICTLY
                // sequentially here, so search wall time was the
                // SUM of five round trips. They now fly
                // concurrently on the fetch pool and the results
                // render ONCE, below, when all five have settled.
                // Each call keeps its own guard and its own
                // rendered error, and the composition that follows
                // is unchanged.
                val audiusF = fetchPool.submit<List<Track>?> {
                    fetch("/tracks/search?query=${URLEncoder.encode(q, "UTF-8")}&limit=25")
                }
                val ytSongsF = if (mode == "audius") null else fetchPool.submit<Pair<SongSearchResult?, String?>> {
                    try {
                        YoutubeSource.searchSongs(q) to null as String?
                    } catch (t: Throwable) {
                        null to shortErr(t)
                    }
                }
                val ytArtistsF = if (mode == "audius") null else fetchPool.submit<Pair<List<YtmArtistRef>?, String?>> {
                    try {
                        YtmApi.searchArtists(q) to null as String?
                    } catch (t: Throwable) {
                        null to shortErr(t)
                    }
                }
                val ytAlbumsF = if (mode == "audius") null else fetchPool.submit<Pair<List<YtmAlbumRef>?, String?>> {
                    try {
                        YtmApi.searchAlbums(q) to null as String?
                    } catch (t: Throwable) {
                        null to shortErr(t)
                    }
                }
                val ytPlaylistsF = if (mode == "audius") null else fetchPool.submit<Pair<List<YtmPlaylistRef>?, String?>> {
                    try {
                        YtmApi.searchPlaylists(q) to null as String?
                    } catch (t: Throwable) {
                        null to shortErr(t)
                    }
                }
                val audius = try {
                    audiusF.get()
                } catch (_: Exception) {
                    null
                }
                // Every YouTube call is separately guarded and its
                // failure is RENDERED below the results (v3 swallowed
                // the exception and YouTube quietly never appeared).
                // Audius mode fires NO YouTube calls at all.
                val ytSongsRes = ytSongsF?.get()
                val ytSongs: List<Track> = ytSongsRes?.first?.tracks ?: emptyList()
                val ytNote: String? = ytSongsRes?.first?.note
                val ytErr: String? = ytSongsRes?.second
                val ytArtistsRes = ytArtistsF?.get()
                val ytArtists: List<YtmArtistRef> = ytArtistsRes?.first ?: emptyList()
                val ytArtistsErr: String? = ytArtistsRes?.second
                val ytAlbumsRes = ytAlbumsF?.get()
                val ytAlbums: List<YtmAlbumRef> = ytAlbumsRes?.first ?: emptyList()
                val ytAlbumsErr: String? = ytAlbumsRes?.second
                val ytPlaylistsRes = ytPlaylistsF?.get()
                val ytPlaylists: List<YtmPlaylistRef> = ytPlaylistsRes?.first ?: emptyList()
                val ytPlaylistsErr: String? = ytPlaylistsRes?.second
                // One merged song list, YouTube Music FIRST (it is
                // the primary source now), Audius after — both fully
                // present and playable, and next/previous playback
                // flows across sources.
                // Composition follows the source mode: YouTube
                // Music leads; Audius-only in Audius mode; in
                // YouTube mode Audius appears only as the fallback
                // when YouTube songs failed or came back empty.
                val found = mutableListOf<Track>()
                when (mode) {
                    "audius" -> audius?.let { found.addAll(it) }
                    "youtube" -> {
                        if (ytSongs.isNotEmpty()) found.addAll(ytSongs)
                        else audius?.let { found.addAll(it) }
                    }
                    else -> {
                        found.addAll(ytSongs)
                        audius?.let { found.addAll(it) }
                    }
                }
                runOnUiThread {
                    // A stale search's completion must not clear
                    // the NEWER search's in-flight flag (0.6.3):
                    // the epoch check comes first now.
                    if (myEpoch != searchEpoch) return@runOnUiThread
                    searchInFlight = false
                    dropSearchSkeletons()
                    resultsBox.removeAllViews()
                    resultsBox.addView(sectionTitle("Results for \"$q\""))
                    val nothing = found.isEmpty() && ytArtists.isEmpty() &&
                        ytAlbums.isEmpty() && ytPlaylists.isEmpty()
                    if (nothing && isOffline()) {
                        resultsBox.addView(offlineStateView { runSearch(q) })
                    } else if (nothing) {
                        if (audius == null && ytErr != null) {
                            resultsBox.addView(label("Playable results are unavailable right now.", 14f, white50))
                        } else {
                            resultsBox.addView(label("No results", 18f, Color.WHITE, boldTf))
                        }
                    }
                    // Section order (0.6.1): Top result → Songs →
                    // Artists → Albums → Playlists. Songs used to
                    // render LAST, below the fold, behind Artists and
                    // Albums — a title search made the user scroll
                    // and hunt for the actual song.
                    // The sections BELOW the songs render from
                    // onDone (0.6.3): the song rows now build over
                    // several frames, and Artists/Albums/Playlists
                    // must stay under them, in the same order.
                    val renderTail = {
                        if (ytArtists.isNotEmpty()) {
                            resultsBox.addView(sectionTitle("Artists"))
                            ytArtists.forEach { resultsBox.addView(artistResultRow(it)) }
                        }
                        if (ytAlbums.isNotEmpty()) {
                            resultsBox.addView(sectionTitle("Albums"))
                            ytAlbums.forEachIndexed { i, album ->
                                if (i > 0) resultsBox.addView(hairline())
                                resultsBox.addView(albumResultRow(album))
                            }
                        }
                        if (ytPlaylists.isNotEmpty()) {
                            resultsBox.addView(sectionTitle("Playlists"))
                            ytPlaylists.forEachIndexed { i, ref ->
                                if (i > 0) resultsBox.addView(hairline())
                                resultsBox.addView(ytmPlaylistRow(ref))
                            }
                        }
                        // Source status (0.6.13 scrub): failures
                        // are stated PLAINLY — no source names,
                        // no raw errors on screen; the detail
                        // goes to the log.
                        val errors = listOfNotNull(
                            ytErr?.let { "songs: $it" },
                            ytArtistsErr?.let { "artists: $it" },
                            ytAlbumsErr?.let { "albums: $it" },
                            ytPlaylistsErr?.let { "playlists: $it" }
                        )
                        if (errors.isNotEmpty()) {
                            android.util.Log.e(
                                "Search", "source errors: " + errors.joinToString(" · ")
                            )
                            resultsBox.addView(errorLine("Some results couldn't load right now."))
                        }
                        if (mode == "youtube" && ytSongs.isEmpty() && !audius.isNullOrEmpty()) {
                            // Search-level fallback, stated on
                            // screen: the main catalog failed or
                            // came back empty, so the other
                            // catalog is carrying this search.
                            resultsBox.addView(statusLine("Some songs couldn't load — showing other results instead."))
                        }
                        if (mode == "audius") {
                            resultsBox.addView(statusLine("Showing the community catalog only."))
                        }
                        if (ytNote != null) {
                            android.util.Log.d("Search", "song search note: $ytNote")
                        }
                    }
                    if (found.isNotEmpty()) {
                        resultsBox.addView(sectionTitle("Top result"))
                        resultsBox.addView(topResultCard(found.first(), found, q))
                        resultsBox.addView(sectionTitle("Songs"))
                        setQueue(found)
                        // Chunked (audit S1): searchInFlight stays
                        // true until the rows land so the Search
                        // root never snapshots half-built.
                        searchInFlight = true
                        val genAtRender = generation
                        addRowsChunked(
                            found, resultsBox,
                            queueContext = found,
                            contextLabel = "Search" to q,
                            alive = { myEpoch == searchEpoch && genAtRender == generation },
                            onDone = { completed ->
                                searchInFlight = false
                                if (completed) renderTail()
                            }
                        )
                    } else {
                        renderTail()
                    }
                }
            }
        }

        // The search field is the FIRST thing on the screen, above
        // the source selector, and impossible to miss: full width,
        // 48dp tall, white text with a visible cursor, and a clear
        // (✕) button while it holds text. v5's field sat UNDER the
        // segmented control at 38dp with no clear button, and the
        // activity declared no soft-input mode, so typed text could
        // end up hidden behind the keyboard — a tester searched and
        // never saw her own query (2026-11-07). The manifest now
        // sets adjustResize; submitting keeps the query in the field
        // and echoes it over the results ("Results for …").
        val field = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(38, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
            setPadding(dp(16), 0, dp(8), 0)
        }
        val fLp = LinearLayout.LayoutParams(-1, dp(50))
        fLp.topMargin = dp(14)
        field.layoutParams = fLp
        field.addView(icon(R.drawable.ic_search, white50), LinearLayout.LayoutParams(dp(18), dp(18)))
        val clearBtn = label("✕", 17f, white55).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            isClickable = true
            contentDescription = "Clear search"
            setOnClickListener {
                input.text?.clear()
                dropSearchSkeletons()
                cancelSuggestions()
                suggestBox.visibility = View.GONE
                resultsBox.removeAllViews()
                resultsBox.visibility = View.GONE
                browseBox.visibility = View.VISIBLE
                input.requestFocus()
            }
        }
        input = EditText(this).apply {
            hint = "Artists, Songs, Lyrics and More"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            setTextSize(16.5f)
            setSingleLine(true)
            background = null
            isCursorVisible = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(8), 0, 0, 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    clearBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    // 0.6.17: typing drives the suggestions panel.
                    onQueryTyped(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    runSearch(text.toString())
                    // Results get the screen; the query stays in the
                    // field above them and is echoed over the results.
                    val imm = getSystemService(INPUT_METHOD_SERVICE)
                        as? android.view.inputmethod.InputMethodManager
                    imm?.hideSoftInputFromWindow(windowToken, 0)
                    clearFocus()
                    true
                } else false
            }
        }
        field.addView(input, LinearLayout.LayoutParams(0, -1, 1f))
        field.addView(clearBtn, LinearLayout.LayoutParams(dp(38), -1))
        // Pull-to-refresh hook (0.6.13): re-runs the visible
        // query on THIS live screen (the closure owns the real
        // results box), never a rebuild that would lose it.
        searchRerun = { runSearch(input.text?.toString().orEmpty()) }
        // 0.6.17: activity-level bridges for the suggestion and
        // history rows (see applySearchQuery).
        searchRunSearch = { q -> runSearch(q) }
        searchInput = input

        // Source selector: the same three states as Settings →
        // Music source, two-way synced through the one preference.
        // Glass pill track, accent fill on the active segment.
        val segRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = solidBg(999f, surface2)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val segLp = LinearLayout.LayoutParams(-1, dp(40))
        segLp.topMargin = dp(12)
        segRow.layoutParams = segLp
        val segViews = ArrayList<Pair<String, TextView>>()
        fun renderSegs() {
            val active = sourceMode()
            segViews.forEach { (mode, tv) ->
                val selected = mode == active
                // Spotify chip treatment: white pill, black text.
                tv.background = if (selected) {
                    GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(999).toFloat()
                    }
                } else null
                tv.setTextColor(if (selected) Color.BLACK else white55)
            }
        }
        listOf(
            "youtube" to "Main catalog",
            "audius" to "Community",
            "both" to "Both"
        ).forEach { (mode, name) ->
            val tv = label(name, 13f, white55, mediumTf).apply {
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener {
                    if (sourceMode() != mode) {
                        setSourceMode(mode)
                        renderSegs()
                        val q = input.text?.toString().orEmpty()
                        if (q.isNotBlank()) runSearch(q)
                    }
                }
            }
            segRow.addView(tv, LinearLayout.LayoutParams(0, -1, 1f))
            segViews += mode to tv
        }
        renderSegs()
        content.addView(field)
        content.addView(segRow)

        // Suggestions panel (0.6.17): lives between the source
        // selector and the results; hidden unless typing produced
        // rows for it.
        suggestBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        content.addView(suggestBox)

        resultsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        content.addView(resultsBox)

        browseBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Query history (0.6.17) heads the browse state; the
        // block hides itself when the history is empty. The track
        // block below it is play history, and is now labeled as
        // what it is (it wore the "Recent Searches" title before
        // real search history existed).
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        browseBox.addView(historyBox)
        browseBox.addView(
            settingsRow(
                "Open a Video Link",
                "Play or download a pasted video link as audio",
                iconRes = R.drawable.ic_share
            ) { openLinkFromClipboard() }
        )
        renderSearchHistory()
        browseBox.addView(sectionTitle("Recently Played"))
        if (recentTracks.isEmpty()) {
            browseBox.addView(label("Tracks you play will appear here.", 14.5f, white50))
        } else {
            recentTracks.take(4).forEach { track -> browseBox.addView(recentRow(track)) }
        }
        browseBox.addView(sectionTitle("Browse Categories"))
        val categories = listOf(
            Triple("Bass", Color.argb(96, 252, 60, 68), "bass"),
            Triple("Electronic", Color.argb(102, 125, 42, 232), "electronic"),
            Triple("Mixes", Color.argb(96, 10, 132, 255), "mix"),
            Triple("Radio", Color.argb(96, 255, 159, 10), "radio")
        )
        for (rowIdx in 0 until 2) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                if (rowIdx > 0) setPadding(0, dp(13), 0, 0)
            }
            for (colIdx in 0 until 2) {
                val (name, tint, term) = categories[rowIdx * 2 + colIdx]
                val cardLp = LinearLayout.LayoutParams(0, dp(104), 1f)
                if (colIdx == 0) cardLp.marginEnd = dp(13)
                rowLayout.addView(categoryCard(name, tint) {
                    // The field shows what was actually searched.
                    input.setText(term)
                    runSearch(term)
                }, cardLp)
            }
            browseBox.addView(rowLayout)
        }
        // Honest label: the four cards above run a SEARCH for their
        // term. Real catalog browsing lives in Moods & Genres below.
        browseBox.addView(statusLine("These four cards run a search."))
        browseBox.addView(sectionTitle("Moods & Genres"))
        val moodsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        browseBox.addView(moodsBox)
        renderMoodsInto(moodsBox, gen, "Moods live in the main catalog — switch the source above to browse them.")
        content.addView(browseBox)

        if (tracks.isEmpty()) {
            executor.execute {
                val result = fetch("/tracks/trending?limit=25")
                runOnUiThread {
                    if (gen != generation || result == null) return@runOnUiThread
                    tracks.clear()
                    tracks.addAll(result)
                    categoryArtViews.forEachIndexed { i, iv ->
                        tracks.getOrNull(i)?.let { ArtworkLoader.load(it.artworkLarge ?: it.artworkSmall, iv) }
                    }
                }
            }
        } else {
            categoryArtViews.forEachIndexed { i, iv ->
                tracks.getOrNull(i)?.let { ArtworkLoader.load(it.artworkLarge ?: it.artworkSmall, iv) }
            }
        }
    }

    private fun categoryCard(name: String, tint: Int, onClick: () -> Unit): FrameLayout {
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(surface)
                cornerRadius = dp(13).toFloat()
            }
            clipToOutline = true
            setOnClickListener { onClick() }
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        categoryArtViews.add(img)
        card.addView(img, FrameLayout.LayoutParams(-1, -1))
        card.addView(View(this).apply { setBackgroundColor(tint) }, FrameLayout.LayoutParams(-1, -1))
        val tv = label(name, 16.5f, Color.WHITE, boldTf).apply {
            setPadding(dp(13), 0, dp(13), dp(10))
            setShadowLayer(6f, 0f, 1f, Color.argb(115, 0, 0, 0))
        }
        card.addView(tv, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        return card
    }

    private fun recentRow(track: Track): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
            rippleRect()
            setOnClickListener { play(track) }
            setOnLongClickListener {
                showTrackMenu(track)
                true
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 8)
        }
        ArtworkLoader.load(track.artworkSmall ?: track.artworkLarge, img, null, dp(46))
        row.addView(img, LinearLayout.LayoutParams(dp(46), dp(46)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        text.addView(label(track.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        text.addView(label(track.artist, 14f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    // ---------------------------------------------------------------- settings / empty

    /** Small-caps group header, the reference apps' settings shape. */
    private fun settingsGroupHeader(text: String): TextView {
        // Breathing room (0.6.4, WS-3): sections were separated
        // by 26dp above and only 4dp below the header, so groups
        // read as one cramped column. 34/10 gives each section a
        // visible start.
        val tv = label(text.uppercase(), 12.5f, white50, semiboldTf).apply { letterSpacing = 0.08f }
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.topMargin = dp(34)
        lp.bottomMargin = dp(10)
        tv.layoutParams = lp
        return tv
    }

    /** Tappable settings row: title + optional subtitle + chevron. */
    private fun settingsRow(
        title: String,
        subtitle: String?,
        titleColor: Int = Color.WHITE,
        iconRes: Int? = null,
        iconTint: Int = white55,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Spacing pass (0.6.4, WS-3): rows were 11dp-padded
            // (~45dp single-line — under the 48dp touch floor —
            // and visually tight). 15dp padding + a 60dp floor
            // puts every row at a comfortable, consistent height.
            setPadding(0, dp(15), 0, dp(15))
            minimumHeight = dp(60)
            rippleRect()
            isClickable = true
            setOnClickListener { onClick() }
        }
        // Leading glyph (0.6.1 icon pass, 24dp since WS-3):
        // secondary tint — accent only where the row itself is
        // accent-relevant (Theme color passes iconTint = accent).
        if (iconRes != null) {
            val ivLp = LinearLayout.LayoutParams(dp(24), dp(24))
            ivLp.marginEnd = dp(14)
            row.addView(icon(iconRes, iconTint), ivLp)
        }
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text.addView(label(title, 16f, titleColor))
        if (subtitle != null) {
            val sub = label(subtitle, 13.5f, white50)
            val subLp = LinearLayout.LayoutParams(-1, -2)
            subLp.topMargin = dp(3)
            text.addView(sub, subLp)
        }
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label("›", 22f, white50))
        return row
    }

    private fun fmtBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /** Signed seconds label for a lyric offset, e.g. "+0.3s". */
    private fun fmtOffset(ms: Long): String {
        val sign = if (ms < 0) "−" else "+"
        return "$sign${"%.1f".format(kotlin.math.abs(ms) / 1000f)}s"
    }

    /** Global default lyric offset picker (Settings → Playback):
     *  − / + steppers in 0.1s steps over ±5s + Reset. Applies to
     *  every track without its own per-track offset. */
    private fun showGlobalOffsetSheet() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val value = label(fmtOffset(LyricOffsets.globalMs(this)), 20f, Color.WHITE, boldTf).apply {
            gravity = Gravity.CENTER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun stepper(txt: String, delta: Long): TextView =
            label(txt, 26f, Color.WHITE, boldTf).apply {
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dp(18), dp(8), dp(18), dp(8))
                setOnClickListener {
                    val now = (LyricOffsets.globalMs(this@MainActivity) + delta)
                        .coerceIn(-5000L, 5000L)
                    LyricOffsets.setGlobalMs(this@MainActivity, now)
                    value.text = fmtOffset(now)
                }
            }
        row.addView(stepper("−", -100L), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(value, LinearLayout.LayoutParams(0, -2, 1.4f))
        row.addView(stepper("+", 100L), LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(row)
        box.addView(label("Reset", 15f, accent, mediumTf).apply {
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(0, dp(10), 0, dp(6))
            setOnClickListener {
                LyricOffsets.setGlobalMs(this@MainActivity, 0L)
                value.text = fmtOffset(0L)
            }
        })
        android.app.AlertDialog.Builder(this).setTitle("Lyrics sync offset").setView(box)
            .setPositiveButton("Done") { _, _ -> showSettings() }.show().also { glassifyDialog(it) }
    }

    /** Crossfade length picker: a real 0–12s slider (0 = off, the
     *  default). Writes the same "crossfade_seconds" pref the player
     *  reads on every transition, so changes apply to the next track
     *  change with no restart. */
    private fun showCrossfadeSheet() {
        val current = crossfadeSec()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val value = label(
            if (current == 0) "Off" else "$current seconds", 16f, Color.WHITE, mediumTf
        )
        box.addView(value)
        val seek = SeekBar(this).apply {
            max = 12
            progress = current
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    value.text = if (progress == 0) "Off" else "$progress seconds"
                    getPreferences(MODE_PRIVATE).edit()
                        .putInt("crossfade_seconds", progress).apply()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val sLp = LinearLayout.LayoutParams(-1, -2)
        sLp.topMargin = dp(10)
        box.addView(seek, sLp)
        box.addView(
            label("Applies when one track flows into the next. Repeat One never fades.", 13f, white50)
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Crossfade")
            .setView(box)
            .setPositiveButton("Done") { _, _ -> showSettings() }
            .show().also { glassifyDialog(it) }
    }

    /** Built-in equalizer sheet (0.6.8): master switch, preset
     *  chips, one vertical slider per band and a bass-boost
     *  slider — every control wired straight to [EqController],
     *  which persists the change and pushes it to the live audio
     *  session in the same call. The pre-0.6.8 system effects
     *  panel stays one tap away at the bottom. Lives in Settings
     *  → Audio, on the row that used to open the system panel
     *  directly: a sheet, like Crossfade and the lyrics offset,
     *  because that is this app's settings idiom. */
    private fun showEqualizerSheet() {
        // Attach to the live session first (owner-only, like the
        // state funnel) so band count, centres and range are the
        // device's real ones, not the cached profile.
        if (PlayerRegistry.isOwner(instanceId)) {
            eqController.sync(player?.audioSessionId ?: 0)
        }
        val bands = eqController.uiBandCount()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(6), dp(24), 0)
        }
        var refreshChips: () -> Unit = {}
        var refreshSliders: () -> Unit = {}

        // Master switch.
        val masterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        masterRow.addView(
            label("Equalizer", 16f, Color.WHITE, mediumTf),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
        masterRow.addView(Switch(this).apply {
            isChecked = eqController.enabled
            thumbTintList = ColorStateList.valueOf(accent)
            trackTintList = ColorStateList.valueOf(accent)
            setOnCheckedChangeListener { _, checked -> eqController.enabled = checked }
        })
        box.addView(masterRow)

        // Preset chips. "Custom" is a state, not a chip: moving
        // any slider selects it and every chip simply unlights.
        val chips = mutableMapOf<String, TextView>()
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, dp(2))
        }
        for (name in EqController.PRESETS.keys) {
            val chip = label(name, 13.5f, white55, mediumTf).apply {
                gravity = Gravity.CENTER
                isClickable = true
                // 0.6.12 FIX (Arz's screenshot, "that long type
                // shi"): the four preset chips together are wider
                // than the dialog on a phone screen, and a plain
                // horizontal row CRUSHES its last chip ("Vocal")
                // into a sliver, wrapping its label one letter per
                // line into a tall pill. Chips are single-line now
                // and the row scrolls horizontally (below), so a
                // chip can never be compressed again.
                maxLines = 1
                isSingleLine = true
                setPadding(dp(13), dp(7), dp(13), dp(7))
                setOnClickListener {
                    eqController.setPreset(name)
                    refreshSliders()
                    refreshChips()
                }
            }
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = dp(8)
            chipRow.addView(chip, lp)
            chips[name] = chip
        }
        // The row sits in a scrollbar-free horizontal scroller:
        // on wide screens it looks identical to a plain row; on
        // narrow ones the chips keep their natural width and the
        // row scrolls instead of crushing the last chip.
        val chipScroller = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipRow)
        }
        box.addView(chipScroller)
        refreshChips = {
            val active = eqController.presetName
            for ((name, chip) in chips) {
                val on = name == active
                chip.setTextColor(if (on) accent else white55)
                chip.background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (on) surface2 else Color.TRANSPARENT)
                    setStroke(dp(1), if (on) accent else white50)
                }
            }
        }

        // Band sliders: horizontal SeekBars rotated -90° inside
        // fixed-height frames — the stock way to get vertical
        // sliders from the framework widget. Progress 0..200
        // maps to the stored fraction -1..+1.
        val seekbars = arrayOfNulls<SeekBar>(bands)
        val valueLabels = arrayOfNulls<TextView>(bands)
        val sliderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        for (band in 0 until bands) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val value = label(eqController.dbLabel(band), 11f, white55, mediumTf).apply {
                gravity = Gravity.CENTER
            }
            valueLabels[band] = value
            col.addView(value)
            val seek = SeekBar(this).apply {
                max = 200
                progress = ((eqController.bandFraction(band) + 1f) * 100f).toInt()
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                rotation = -90f
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        eqController.setBandFraction(band, progress / 100f - 1f)
                        valueLabels[band]?.text = eqController.dbLabel(band)
                        refreshChips()
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            seekbars[band] = seek
            val frame = FrameLayout(this)
            val seekLp = FrameLayout.LayoutParams(dp(150), dp(44))
            seekLp.gravity = Gravity.CENTER
            frame.addView(seek, seekLp)
            val frameLp = LinearLayout.LayoutParams(-1, dp(158))
            frameLp.topMargin = dp(4)
            col.addView(frame, frameLp)
            col.addView(
                label(eqController.centerLabel(band), 11f, white55, mediumTf).apply {
                    gravity = Gravity.CENTER
                }
            )
            sliderRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.addView(sliderRow)
        refreshSliders = {
            for (band in 0 until bands) {
                seekbars[band]?.progress =
                    ((eqController.bandFraction(band) + 1f) * 100f).toInt()
                valueLabels[band]?.text = eqController.dbLabel(band)
            }
        }

        // Bass boost: one horizontal slider, percent of the
        // audiofx strength range.
        val bassValue = label(
            "Bass boost · ${eqController.bassStrength / 10}%", 14f, Color.WHITE, mediumTf
        )
        val bassLp = LinearLayout.LayoutParams(-1, -2)
        bassLp.topMargin = dp(16)
        box.addView(bassValue, bassLp)
        box.addView(SeekBar(this).apply {
            max = 100
            progress = eqController.bassStrength / 10
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    eqController.setBassStrength(progress * 10)
                    bassValue.text = "Bass boost · $progress%"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        lateinit var dialog: android.app.AlertDialog
        box.addView(label("System effects panel instead", 13.5f, accent, mediumTf).apply {
            isClickable = true
            setPadding(0, dp(14), 0, dp(4))
            setOnClickListener {
                dialog.dismiss()
                openEqualizer()
            }
        })
        dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Equalizer")
            .setView(box)
            .setPositiveButton("Done") { _, _ -> showSettings() }
            .create()
        refreshChips()
        dialog.show()
        glassifyDialog(dialog)
        // The stock dialog button wears the PHONE's theme color
        // (a random green on Arz's Realme) — tint it to the app
        // accent so the sheet reads as one designed surface.
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
    }

    private fun setStreamQuality(q: String) {
        getPreferences(MODE_PRIVATE).edit().putString("stream_quality", q).apply()
        val name = when (q) {
            "data" -> "Data saver"
            "high" -> "High"
            else -> "Normal"
        }
        Toast.makeText(this, "Streaming quality: $name", Toast.LENGTH_SHORT).show()
        showSettings()
    }

    /**
     * Opens the device's system audio-effects panel (equalizer) for
     * the player's audio session. Some devices ship no panel at all;
     * that case gets an honest message, not a dead row.
     */
    private fun openEqualizer() {
        val sessionId = try {
            player?.audioSessionId
        } catch (_: Exception) {
            null
        } ?: 0
        val intent = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL).apply {
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
            putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No system equalizer available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun showLicenses() {
        pushNav("licenses") { showLicenses() }
        generation++
        beginScreen("Licenses", showAvatar = false)
        fun block(title: String, body: String, first: Boolean) {
            val h = label(title, 17f, Color.WHITE, boldTf)
            val hLp = LinearLayout.LayoutParams(-1, -2)
            if (!first) hLp.topMargin = dp(24)
            h.layoutParams = hLp
            content.addView(h)
            content.addView(label(body, 14f, white55))
        }
        block(
            "NewPipe Extractor",
            "Copyright (C) 2015-2026 the NewPipe team and contributors.\n" +
                "Licensed under the GNU General Public License v3.0 (GPL-3.0). " +
                "This app uses it to resolve YouTube streams on-device; no part of it is a server.\n" +
                "Source: github.com/TeamNewPipe/NewPipeExtractor\n" +
                "Full license text: gnu.org/licenses/gpl-3.0",
            first = true
        )
        block(
            "Rhino (Mozilla)",
            "JavaScript engine bundled with NewPipe Extractor.\n" +
                "Licensed under the Mozilla Public License 2.0 (MPL-2.0).\n" +
                "Source: github.com/mozilla/rhino",
            first = false
        )
        block(
            "Poppins (typeface)",
            "Copyright 2020 The Poppins Project Authors (github.com/itfoundry/Poppins).\n" +
                "Licensed under the SIL Open Font License, Version 1.1. Poppins is the app's " +
                "bundled typeface (Regular / Medium / SemiBold / Bold), fetched from the " +
                "google/fonts repository.\n" +
                "License: scripts.sil.org/OFL",
            first = false
        )
        block(
            "AndroidLiquidGlass (Backdrop)",
            "Copyright 2025 Kyant. Licensed under the Apache License, Version 2.0. " +
                "The liquid-glass lens shader (rounded-rect SDF refraction and dispersion) " +
                "in the floating chrome is vendored from this project.\n" +
                "Source: github.com/Kyant0/AndroidLiquidGlass\n" +
                "Full license text: apache.org/licenses/LICENSE-2.0",
            first = false
        )
        block(
            "Coil, OkHttp, Palette, coroutines, serialization",
            "Artwork loading and disk cache by Coil (coil-kt), HTTP transport by OkHttp " +
                "(Square), ambient colors by AndroidX Palette, concurrency and JSON by " +
                "JetBrains kotlinx. All licensed under the Apache License, Version 2.0.\n" +
                "Sources: github.com/coil-kt/coil, github.com/square/okhttp, " +
                "developer.android.com/jetpack/androidx, github.com/Kotlin/kotlinx.coroutines, " +
                "github.com/Kotlin/kotlinx.serialization",
            first = false
        )
        block(
            "Material Symbols icons",
            "Core icons are Material Symbols Rounded by Google, licensed under the " +
                "Apache License, Version 2.0.\n" +
                "Source: github.com/google/material-design-icons",
            first = false
        )
        block(
            "Trademarks",
            "YouTube and YouTube Music are trademarks of Google LLC. " +
                "Audius is a trademark of Audius, Inc. arzxsh is not affiliated with or endorsed by either.",
            first = false
        )
    }

    /**
     * Full settings surface, grouped like the reference apps
     * (Playback / Audio / Downloads & storage / Appearance / About).
     * Every row works; rows whose behavior cannot be implemented for
     * real (volume normalization — no per-track loudness metadata
     * exists from either source) are omitted, not faked.
     */
    private fun showSettings() {
        navRoot("tab:settings") { showSettings() }
        generation++
        beginScreen("Settings", showAvatar = false)

        content.addView(settingsGroupHeader("Playback"))
        content.addView(
            settingsRow(
                "Music source",
                sourceModeName(sourceMode()) + " · search, home and playback follow this",
                iconRes = R.drawable.ic_radio
            ) {
                showMenu(
                    "Music source",
                    listOf(
                        "Main catalog" to { setSourceMode("youtube"); showSettings() },
                        "Community" to { setSourceMode("audius"); showSettings() },
                        "Both" to { setSourceMode("both"); showSettings() }
                    )
                )
            }
        )
        val qualityName = when (streamQuality()) {
            "data" -> "Data saver"
            "high" -> "High"
            else -> "Normal"
        }
        val qualitySub = if (dataSaverOn()) {
            "Data saver mode is on — the lowest stream quality is used"
        } else {
            "$qualityName · steers stream selection"
        }
        content.addView(settingsRow("Streaming quality", qualitySub, iconRes = R.drawable.ic_signal) {
            showMenu(
                "Streaming quality", listOf(
                    "Data saver" to { setStreamQuality("data") },
                    "Normal" to { setStreamQuality("normal") },
                    "High" to { setStreamQuality("high") }
                )
            )
        })
        content.addView(setting("Data saver", false) { showSettings() })
        content.addView(setting("Autoplay", true))
        val cfSec = crossfadeSec()
        content.addView(
            settingsRow(
                "Crossfade",
                if (cfSec == 0) "Off · tracks hard-cut, as before" else "$cfSec seconds between tracks",
                iconRes = R.drawable.ic_crossfade
            ) { showCrossfadeSheet() }
        )
        content.addView(setting("Gapless playback", true))
        content.addView(
            label(
                if (cfSec > 0) {
                    "Crossfade is on and handles transitions — gapless applies when crossfade is 0"
                } else {
                    "The next song loads before this one ends, so tracks flow with no gap"
                },
                12.5f, white50
            ).apply { setPadding(dp(38), 0, 0, dp(10)) }
        )
        // 0.6.20: the last transition's outcome, recorded by the
        // player (see recordTransition) — makes the next phone
        // test conclusive about which path a boundary took.
        content.addView(
            label(
                "Last transition: " +
                    (getPreferences(MODE_PRIVATE).getString("last_transition", null)
                        ?: "none recorded yet"),
                12.5f, white50
            ).apply { setPadding(dp(38), 0, 0, dp(10)) }
        )
        content.addView(
            settingsRow(
                "Lyrics sync offset",
                "${fmtOffset(LyricOffsets.globalMs(this))} · default for tracks without their own offset",
                iconRes = R.drawable.ic_lyrics
            ) { showGlobalOffsetSheet() }
        )

        content.addView(settingsGroupHeader("Audio"))
        val eqSub = if (!eqController.enabled) {
            "Off"
        } else {
            "Built-in · ${eqController.presetName} preset"
        }
        content.addView(settingsRow("Equalizer", eqSub, iconRes = R.drawable.ic_equalizer) {
            showEqualizerSheet()
        })

        content.addView(settingsGroupHeader("Downloads & storage"))
        // Download quality (0.6.11): downloads get their OWN
        // quality choice instead of silently inheriting the
        // streaming one. It steers the same resolver pick the
        // streaming quality steers — smallest file, balanced,
        // or the best format the source offers — for downloads
        // only; streaming is untouched.
        val dlQualitySub = if (dataSaverOn()) {
            "Data saver mode is on — the smallest files are used"
        } else {
            when (downloadQualityPref()) {
                "data" -> "Data saver · smallest files, fastest downloads"
                "high" -> "High · best quality the source offers"
                "normal" -> "Normal · balanced size and quality"
                else -> "Same as streaming · currently $qualityName"
            }
        }
        content.addView(settingsRow("Download quality", dlQualitySub, iconRes = R.drawable.ic_download) {
            showMenu(
                "Download quality", listOf(
                    "Same as streaming" to { setDownloadQuality("streaming"); showSettings() },
                    "Data saver" to { setDownloadQuality("data"); showSettings() },
                    "Normal" to { setDownloadQuality("normal"); showSettings() },
                    "High" to { setDownloadQuality("high"); showSettings() }
                )
            )
        })
        val dlCount = Downloads.entries(this).size
        val dlBytes = Downloads.storageBytes(this)
        content.addView(settingsRow("Downloads", "$dlCount tracks · ${fmtBytes(dlBytes)} on this device", iconRes = R.drawable.ic_download) {
            setActiveTab("Downloads")
            showDownloads()
        })
        // 0.6.12: the destructive rows that used to live here
        // (Remove all downloads, both cache clears — the cache
        // rows deleted INSTANTLY on tap) moved to the Danger
        // zone section at the bottom of Settings, each behind a
        // warning dialog, per Arz's rule: deleting anything
        // lives in its own section and asks first, so nothing
        // is ever deleted by an accidental tap.

        content.addView(settingsGroupHeader("Appearance & behavior"))
        content.addView(setting("Glass effects", true) { applyGlassChange() })
        content.addView(settingsRow("Theme color", themeName(), iconRes = R.drawable.ic_theme, iconTint = accent) { showThemeSheet() })
        content.addView(setting("Ambient color from artwork", true) { applyAmbient(false) })
        content.addView(setting("Visualizer", true))
        content.addView(
            label("Bars move with playback — no microphone, nothing is captured", 12.5f, white50).apply {
                setPadding(dp(38), 0, 0, dp(10))
            }
        )
        content.addView(setting("Compact mini-player", false))
        content.addView(setting("Reduce motion", false))

        content.addView(settingsGroupHeader("Smart features"))
        content.addView(
            label(
                "Lyrics transliteration (ABC) works offline on this device, no key needed. " +
                    "Vibe playlists, lyrics insight and smart picks run on your own Gemini key. " +
                    "The key is stored only on this device and sent only to Google when a feature runs.",
                13f, white50
            ).apply { setPadding(0, 0, 0, dp(6)) }
        )
        content.addView(
            settingsRow(
                "Gemini API key",
                if (GeminiStore.hasKey(this)) "Saved on this device" else "Not set",
                iconRes = R.drawable.ic_sparkle,
                iconTint = accent
            ) { showGeminiKeyDialog() }
        )
        content.addView(setting("Smart suggestions", false) { on ->
            if (on) current?.let { maybeGeminiSmartTopUp(it) }
        })
        content.addView(
            label(
                "When the queue runs low, Gemini picks what plays next. " +
                    "Smart Shuffle takes over while it is on.",
                12.5f, white50
            ).apply { setPadding(dp(38), 0, 0, dp(10)) }
        )

        content.addView(settingsGroupHeader("Listening presence"))
        content.addView(
            label(
                "Send the current song to your own presence bridge on your network, " +
                    "so it can show what you are listening to. Off by default. " +
                    "Use your laptop's .local address with a token set on the bridge.",
                13f, white50
            ).apply { setPadding(0, 0, 0, dp(6)) }
        )
        content.addView(
            settingsRow(
                "Listening presence",
                if (Presence.enabled(this)) "On" else "Off"
            ) {
                if (Presence.enabled(this)) {
                    Presence.post(this, "stopped", null)
                    Presence.setEnabled(this, false)
                } else {
                    Presence.setEnabled(this, true)
                    if (isPlayingSafe()) current?.let { Presence.post(this, "playing", it) }
                }
                showSettings()
            }
        )
        val presenceStatus = label("○ Bridge checking…", 13f, white50)
            .apply { setPadding(0, 0, 0, dp(6)) }
        content.addView(presenceStatus)
        Presence.checkBridge(this) { running ->
            presenceStatus.text = if (running) {
                "● Bridge running"
            } else {
                "○ Bridge not running. It needs to be running on your laptop " +
                    "or another device on your network."
            }
            presenceStatus.setTextColor(
                if (running) Color.parseColor("#1DB954") else Color.parseColor("#FC3C44")
            )
        }
        content.addView(
            settingsRow("Presence bridge address", Presence.bridgeUrl(this)) {
                showPresenceFieldDialog(
                    "Presence bridge address",
                    Presence.bridgeUrl(this),
                    false
                ) { value -> Presence.setBridgeUrl(this, value) }
            }
        )
        content.addView(
            settingsRow(
                "Presence bridge token",
                if (Presence.hasToken(this)) "Saved on this device" else "Not set"
            ) {
                showPresenceFieldDialog(
                    "Presence bridge token",
                    "",
                    true
                ) { value -> Presence.setToken(this, value) }
            }
        )

        for ((service, serviceLabel) in listOf(
            "discord" to "Show on Discord",
            "instagram" to "Show as Instagram Note",
            "lastfm" to "Scrobble to Last.fm"
        )) {
            content.addView(
                settingsRow(
                    serviceLabel,
                    if (Presence.serviceOn(this, service)) "On" else "Off"
                ) {
                    Presence.setServiceOn(this, service, !Presence.serviceOn(this, service))
                    if (isPlayingSafe()) current?.let { Presence.post(this, "playing", it) }
                    showSettings()
                }
            )
        }
        content.addView(
            settingsRow(
                "Note audience",
                if (Presence.audience(this) == "close_friends") {
                    "Close friends"
                } else {
                    "Followers you follow back"
                }
            ) {
                showMenu(
                    "Note audience",
                    listOf(
                        "Followers you follow back" to {
                            Presence.setAudience(this, "followers")
                            if (isPlayingSafe()) {
                                current?.let { Presence.post(this, "playing", it) }
                            }
                            showSettings()
                        },
                        "Close friends" to {
                            Presence.setAudience(this, "close_friends")
                            if (isPlayingSafe()) {
                                current?.let { Presence.post(this, "playing", it) }
                            }
                            showSettings()
                        }
                    )
                )
            }
        )
        content.addView(
            settingsRow(
                "Private session",
                if (Presence.privateSession) "On · nothing is shared" else "Off"
            ) {
                if (Presence.privateSession) {
                    Presence.unhide(this)
                    if (isPlayingSafe()) current?.let { Presence.post(this, "playing", it) }
                } else {
                    Presence.hide(this, "session", current)
                }
                showSettings()
            }
        )
        content.addView(
            settingsRow("Hide for 1 hour", "Clears what is showing and shares nothing for an hour") {
                Presence.hide(this, "hour", current)
                Toast.makeText(this, "Presence hidden for 1 hour", Toast.LENGTH_SHORT).show()
            }
        )

        content.addView(settingsGroupHeader("About"))
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setPadding(0, dp(2), 0, dp(16))
        })
        // Read from the build, never hardcoded (v4 shipped a stale
        // literal "Version 0.2.0" long after the app had moved on).
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            null
        } ?: "?"
        // About lines get real line gaps (0.6.4, WS-3): they were
        // stacked at the label helper's bare 2dp padding and read
        // as one tight block.
        content.addView(label("Version $ver", 15.5f, Color.WHITE))
        for (line in listOf(
            "arzxsh by Arafat Arzu",
            "Sources · Streaming · Downloads · On-device files",
            "Lyrics · Synced and plain, when available",
            "No DRM bypass, ever."
        )) {
            val lv = label(line, 15.5f, white50)
            val lvLp = LinearLayout.LayoutParams(-1, -2)
            lvLp.topMargin = dp(5)
            content.addView(lv, lvLp)
        }
        content.addView(settingsRow("Open-source licenses", null, iconRes = R.drawable.ic_doc) { showLicenses() })
        content.addView(
            settingsRow(
                "Check for updates",
                "You're on version $ver · new builds land on GitHub",
                iconRes = R.drawable.ic_download
            ) { checkForUpdates(manual = true) }
        )

        // ---- Danger zone (0.6.12, Arz's rule): everything that
        // deletes lives together in its own section at the very
        // bottom of Settings, and every row opens a warning
        // dialog that states the consequence before anything is
        // removed. Nothing in this section acts on first tap.
        content.addView(settingsGroupHeader("Danger zone"))
        if (dlCount > 0) {
            content.addView(settingsRow("Remove all downloads", "Frees ${fmtBytes(dlBytes)} · asks first", errorColor, iconRes = R.drawable.ic_trash) {
                confirmDanger(
                    "Remove all downloads?",
                    "$dlCount downloaded tracks (${fmtBytes(dlBytes)}) will be deleted from this device. " +
                        "This cannot be undone — songs can be downloaded again, but not restored.",
                    "Remove all"
                ) {
                    Downloads.removeAll(this@MainActivity)
                    retainedRoots.remove("Downloads")
                    Toast.makeText(this@MainActivity, "Downloads removed", Toast.LENGTH_SHORT).show()
                    showSettings()
                }
            })
        }
        content.addView(settingsRow("Clear artwork cache", "${fmtBytes(ArtworkLoader.cacheBytes())} in memory · asks first", errorColor, iconRes = R.drawable.ic_image) {
            confirmDanger(
                "Clear artwork cache?",
                "Cached cover images will be removed from memory. They load again on demand; " +
                    "nothing else is affected.",
                "Clear cache"
            ) {
                ArtworkLoader.clearCache()
                Toast.makeText(this@MainActivity, "Artwork cache cleared", Toast.LENGTH_SHORT).show()
                showSettings()
            }
        })
        content.addView(settingsRow("Clear lyrics cache", "${fmtBytes(Lyrics.cacheBytes(this))} on this device · asks first", errorColor, iconRes = R.drawable.ic_storage) {
            confirmDanger(
                "Clear lyrics cache?",
                "Saved lyrics will be deleted from this device, including lyrics fetched for " +
                    "downloaded songs. They are fetched again when you are back online; offline, " +
                    "lyrics will be unavailable until then.",
                "Clear cache"
            ) {
                Lyrics.clearCache(this@MainActivity)
                Toast.makeText(this@MainActivity, "Lyrics cache cleared", Toast.LENGTH_SHORT).show()
                showSettings()
            }
        })
    }

    /** The one warning gate for destructive actions (0.6.12):
     *  a dialog that names the action and its consequence, with
     *  Cancel as the safe default and the destructive button
     *  tinted in the error color. Every delete/clear in the app
     *  routes through here. */
    private fun confirmDanger(
        title: String,
        message: String,
        confirmLabel: String,
        onConfirm: () -> Unit
    ) {
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(confirmLabel) { _, _ -> onConfirm() }
            .create()
        dialog.show()
        glassifyDialog(dialog)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(errorColor)
    }

    // ------------------------------------------------------------ in-app updates (0.6.3, WS-E)

    /**
     * The update check. Manual (the Settings row) ALWAYS reports
     * back — latest, update found, or couldn't check. Automatic
     * (once from onCreate) is throttled to once a day and stays
     * silent unless an update exists; the prompt for a given
     * version is shown at most once ever, so there is no nag
     * loop. The fetch runs on the shared executor: if this
     * instance dies mid-check the result is dropped by the
     * isFinishing/isDestroyed guard.
     */
    private fun checkForUpdates(manual: Boolean) {
        val prefs = getPreferences(MODE_PRIVATE)
        if (!manual) {
            val last = prefs.getLong("update_last_check_ms", 0L)
            if (System.currentTimeMillis() - last < 24L * 3600L * 1000L) return
        }
        prefs.edit().putLong("update_last_check_ms", System.currentTimeMillis()).apply()
        if (manual) {
            Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        }
        executor.execute {
            var rel: UpdateChecker.Release? = null
            var failDetail: String? = null
            try {
                rel = UpdateChecker.fetchLatest(this)
            } catch (e: UpdateChecker.UpdateCheckException) {
                failDetail = e.detail
            } catch (e: Exception) {
                failDetail = e.javaClass.simpleName
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    rel == null -> if (manual) {
                        showUpdateCheckFailed(failDetail)
                    }
                    rel.versionCode > UpdateChecker.installedVersionCode(this) -> {
                        // 0.6.13 reminder bookkeeping: record
                        // the pending update (first-seen is kept
                        // across re-checks of the same version),
                        // prompt as before, and post the
                        // at-most-twice-per-version notification
                        // when one is due.
                        UpdateChecker.recordPending(this, rel)
                        showUpdatePrompt(rel, fromAuto = !manual)
                        if (UpdateChecker.notificationDue(this)) {
                            postUpdateNotification(rel)
                            UpdateChecker.markNotified(this)
                        }
                    }
                    else -> {
                        // Not newer: any pending record is stale
                        // (the installed build caught up, or the
                        // release was pulled) — clear it.
                        UpdateChecker.clearPending(this)
                        if (manual) {
                            Toast.makeText(
                                this,
                                "You're on the latest version (${UpdateChecker.installedVersionName(this)})",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
    }

    /**
     * Manual-check failure (0.6.4, WS-1): never a bare "check
     * your connection" — the dialog carries the real reason
     * (HTTP status / GitHub's message / exception class) as
     * small print, plus a way out to the releases page.
     */
    private fun showUpdateCheckFailed(detail: String?) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Couldn't check for updates")
            .setMessage(
                "The check didn't reach GitHub.\n\nDetails: ${detail ?: "unknown error"}"
            )
            .setPositiveButton("OK", null)
            .setNeutralButton("Releases page") { _, _ ->
                try {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.RELEASES_PAGE_URL))
                    )
                } catch (_: Exception) {
                    // No browser either: the Settings row can be retried.
                }
            }
            .show().also { glassifyDialog(it) }
    }

    /** True while the update dialog is on screen (0.6.13):
     *  the check, the Settings row and the start-up reminder
     *  all funnel into showUpdatePrompt, and none of them may
     *  stack a second dialog over the first. */
    private var updatePromptShowing = false

    /**
     * The update dialog, from three doors (0.6.13): the update
     * check itself (auto — at most once per version, EVER, via
     * the prompted-code pref), a manual Settings tap (always),
     * and the reminder path (fromReminder — the 24h-cadence
     * re-prompt for a pending update the user hasn't installed;
     * it bypasses the once-ever auto gate but stamps the
     * reminder clock, and "Later" stamps it too, so the dialog
     * can never nag more than once a day). The showing guard
     * keeps the doors from stacking dialogs on each other.
     */
    private fun showUpdatePrompt(
        rel: UpdateChecker.Release,
        fromAuto: Boolean,
        fromReminder: Boolean = false
    ) {
        if (updatePromptShowing || isFinishing || isDestroyed) return
        if (fromAuto && !fromReminder) {
            // Auto-prompts: at most once per version, ever.
            val prefs = getPreferences(MODE_PRIVATE)
            if (prefs.getInt("update_prompted_code", 0) >= rel.versionCode) return
            prefs.edit().putInt("update_prompted_code", rel.versionCode).apply()
        }
        // If this version is the recorded pending update, the
        // dialog showing IS a reminder — stamp the clock.
        val pending = UpdateChecker.pendingRelease(this)
        if (pending != null && pending.versionCode == rel.versionCode) {
            UpdateChecker.markReminded(this)
        }
        val notes = rel.notes.trim().let {
            if (it.length > 600) it.substring(0, 600) + "…" else it
        }
        updatePromptShowing = true
        android.app.AlertDialog.Builder(this)
            .setTitle("Update available — ${rel.versionName}")
            .setMessage(if (notes.isEmpty()) "A new version of arzxsh is ready to install." else notes)
            .setPositiveButton("Update") { _, _ -> startUpdateDownload(rel) }
            .setNegativeButton("Later", null)
            .setOnDismissListener { updatePromptShowing = false }
            .show().also { glassifyDialog(it) }
    }

    /** The reminder notification for a pending update (0.6.13):
     *  the app's standard channel pattern (PlaybackService's),
     *  posted at most twice per version — once when found, once
     *  more after 48h (UpdateChecker.notificationDue owns the
     *  bookkeeping). Tapping it opens MainActivity, whose
     *  start-up reminder re-shows the update dialog. */
    private fun postUpdateNotification(rel: UpdateChecker.Release) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val mgr = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    "arzxsh-updates", "App updates",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val open = PendingIntent.getActivity(
            this, 21,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, "arzxsh-updates")
            .setSmallIcon(R.drawable.ic_stat_logo)
            .setContentTitle("arzxsh update available")
            .setContentText("Version ${rel.versionName} is ready to install")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        mgr.notify(4712, notif)
    }

    /** App-start reminder (0.6.13): a pending update recorded by
     *  an earlier check re-prompts here when the last reminder
     *  is over 24h old. pendingRelease() itself clears the
     *  record once the installed build has caught up, so an
     *  updated app never reminds about itself. */
    private fun maybeRemindPendingUpdate() {
        val pending = UpdateChecker.pendingRelease(this) ?: return
        val last = UpdateChecker.pendingLastReminded(this)
        if (System.currentTimeMillis() - last > UpdateChecker.REMIND_AFTER_MS) {
            showUpdatePrompt(pending, fromAuto = false, fromReminder = true)
        }
    }

    private fun startUpdateDownload(rel: UpdateChecker.Release) {
        // Already downloaded (e.g. returning from the
        // unknown-sources grant): straight to the installer.
        UpdateChecker.downloadedApk(this, rel)?.let { file ->
            promptInstall(file, rel)
            return
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Downloading ${rel.versionName}…")
            .setView(bar)
            .setNegativeButton("Later", null)
            .create()
        dialog.show()
        glassifyDialog(dialog)
        // The download itself lives on UpdateChecker's
        // process-lifetime executor (the WS-D survival rule):
        // dismissing this dialog — or this activity dying —
        // cannot interrupt it; the finished APK stays cached
        // and the next Update tap goes straight to install.
        UpdateChecker.downloadApk(
            this, rel,
            onProgress = { pct ->
                runOnUiThread { if (!isFinishing && !isDestroyed) bar.progress = pct }
            },
            onDone = { file, errDetail ->
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (file != null) {
                        promptInstall(file, rel)
                    } else {
                        Toast.makeText(
                            this,
                            "The update download failed" +
                                (errDetail?.let { " ($it)" } ?: "") +
                                ". Opening the release page instead.",
                            Toast.LENGTH_LONG
                        ).show()
                        openReleasePage(rel)
                    }
                }
            }
        )
    }

    /**
     * Hands the downloaded APK to the system installer. On
     * Android 8+ the per-app unknown-sources grant comes first:
     * if arzxsh may not install yet, the user is sent to that
     * one system toggle (their tap, never ours); the APK stays
     * downloaded, so Update → install is immediate afterwards.
     * Any failure falls back to the release page.
     */
    private fun promptInstall(file: java.io.File, rel: UpdateChecker.Release) {
        if (android.os.Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                this,
                "One system step: allow installs from arzxsh, then tap Update again.",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                openReleasePage(rel)
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
            openReleasePage(rel)
        }
    }

    private fun openReleasePage(rel: UpdateChecker.Release) {
        if (rel.pageUrl.isEmpty()) return
        // 0.6.13 audit fix: the URL comes from a remote JSON —
        // only ever hand the browser an https github.com page.
        val uri = try {
            Uri.parse(rel.pageUrl)
        } catch (_: Exception) {
            return
        }
        if (uri.scheme != "https" || uri.host != "github.com") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            // No browser either: the Settings row can be retried.
        }
    }

    private fun showEmpty(title: String, heading: String, message: String) {
        generation++
        beginScreen(title, showAvatar = false)
        content.addView(sectionTitle(heading))
        content.addView(label(message, 15f, white50))
    }

    // ---------------------------------------------------------------- rows

    /**
     * Search "Top result" hero card (0.6.1, the YouTube Music /
     * Spotify pattern): the songs bucket's first hit, large, at the
     * very top of the results. Tapping plays it inside the search
     * queue context (same queue the Songs rows use); the ⋯ keeps
     * the full track menu. The song ALSO stays in the Songs list
     * below, like the reference apps — the hero is a shortcut, not
     * a move. Per source mode the bucket differs, and so does the
     * hero: Audius mode's hero is the first Audius song; Both mode
     * merges YouTube-first, so the hero is the YouTube hit when one
     * exists; YouTube mode with YouTube down heroes the Audius
     * fallback song, matching the list under it.
     */
    private fun topResultCard(track: Track, queueContext: List<Track>, q: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidBg(14f, surface2)
            setPadding(dp(12), dp(12), dp(6), dp(12))
            isClickable = true
            setOnClickListener {
                setQueue(queueContext)
                setPlayContext("Search", q)
                play(track)
            }
            setOnLongClickListener {
                showTrackMenu(track)
                true
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 12)
        }
        ArtworkLoader.load(
            track.artworkLarge ?: track.artworkSmall, img,
            track.artworkSmall, dp(76)
        )
        card.addView(img, LinearLayout.LayoutParams(dp(76), dp(76)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(6), 0)
        }
        text.addView(label(track.title, 18f, Color.WHITE, boldTf).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        val sub = if (track.duration > 0) {
            "${track.artist} · ${fmt(track.duration * 1000)}"
        } else {
            track.artist
        }
        text.addView(label(sub, 14.5f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        val moreIcon = icon(R.drawable.ic_more, Color.argb(115, 255, 255, 255)).apply {
            setOnClickListener { showTrackMenu(track) }
        }
        card.addView(moreIcon, LinearLayout.LayoutParams(dp(30), dp(30)))
        return card
    }

    private fun addRows(
        list: List<Track>,
        target: LinearLayout = content,
        withHairlines: Boolean,
        queueContext: List<Track>? = null,
        contextLabel: Pair<String, String>? = null
    ) {
        // One downloaded-keys snapshot per list build (0.6.3,
        // audit S6): rows test set membership instead of running
        // a linear index scan + File.exists() per row on the
        // main thread (a 200-row playlist paid 200 stats).
        val dlKeys = Downloads.downloadedKeys(this)
        list.forEachIndexed { i, track ->
            if (withHairlines && i > 0) target.addView(hairline())
            addTrackRow(track, target, queueContext, contextLabel = contextLabel, dlKeys = dlKeys)
        }
    }

    /** In-flight chunked builds (0.6.3): while > 0, tab roots are
     *  NOT settled — a half-built list must never be snapshotted
     *  into the retention cache (saveCurrentRoot checks this). */
    private var chunkBuildsInFlight = 0

    /**
     * addRows spread across frames (0.6.3, audit S1): the shell
     * lists live inside the app's ONE big ScrollView, where a
     * RecyclerView expanded to full height would bind every row
     * anyway (it has no viewport of its own — no recycling win;
     * the queue overlay, which DOES own its viewport, got the
     * real RecyclerView). The freeze being fixed here is the
     * single synchronous 200-row build on tab switch, so the
     * rows build ~20 per frame instead: the screen paints
     * immediately and fills in over the next few frames.
     * [alive] is the caller's staleness token (screen generation,
     * search epoch): navigate away and the remaining chunks die
     * instead of appending into another screen's tree. [onDone]
     * runs on the UI thread when the last chunk lands (or at
     * once for an empty list) — trailing sections that must
     * stay BELOW the rows go there.
     */
    private fun addRowsChunked(
        list: List<Track>,
        target: LinearLayout,
        withHairlines: Boolean = true,
        queueContext: List<Track>? = null,
        contextLabel: Pair<String, String>? = null,
        menuOverrideFor: ((Int) -> (() -> Unit))? = null,
        alive: () -> Boolean,
        onDone: ((Boolean) -> Unit)? = null,
        playHook: (() -> Unit)? = null
    ) {
        if (list.isEmpty()) {
            onDone?.invoke(true)
            return
        }
        val dlKeys = Downloads.downloadedKeys(this)
        chunkBuildsInFlight++
        var idx = 0
        fun step() {
            // 0.6.13: a dying activity ends the build too — the
            // caller's alive() checks the screen generation, not
            // the instance's life.
            if (isFinishing || isDestroyed || !alive()) {
                chunkBuildsInFlight--
                onDone?.invoke(false)
                return
            }
            val end = minOf(idx + 20, list.size)
            while (idx < end) {
                val track = list[idx]
                if (withHairlines && idx > 0) target.addView(hairline())
                addTrackRow(
                    track, target, queueContext,
                    contextLabel = contextLabel,
                    menuOverride = menuOverrideFor?.invoke(idx),
                    dlKeys = dlKeys,
                    playHook = playHook
                )
                idx++
            }
            if (idx < list.size) {
                handler.post { step() }
            } else {
                chunkBuildsInFlight--
                onDone?.invoke(true)
            }
        }
        step()
    }

    private fun hairline(): View {
        val v = View(this).apply { setBackgroundColor(Color.argb(31, 255, 255, 255)) }
        val lp = LinearLayout.LayoutParams(-1, 1)
        lp.marginStart = dp(60)
        v.layoutParams = lp
        return v
    }

    private fun addTrackRow(
        track: Track,
        target: LinearLayout,
        queueContext: List<Track>? = null,
        contextLabel: Pair<String, String>? = null,
        menuOverride: (() -> Unit)? = null,
        dlKeys: Set<String>? = null,
        playHook: (() -> Unit)? = null
    ) {
        val openMenu = { if (menuOverride != null) menuOverride() else showTrackMenu(track) }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
            rippleRect()
            setOnClickListener {
                if (queueContext != null) setQueue(queueContext)
                if (contextLabel != null) setPlayContext(contextLabel.first, contextLabel.second)
                // Runs after setQueue (which clears the Mix
                // context) and before play(): the queue's owner
                // claiming it — the playlist page uses it to arm
                // Mix for this playback (0.6.19).
                playHook?.invoke()
                play(track)
            }
            setOnLongClickListener {
                openMenu()
                true
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 7)
        }
        ArtworkLoader.load(track.artworkSmall ?: track.artworkLarge, img, null, dp(48))
        row.addView(img, LinearLayout.LayoutParams(dp(48), dp(48)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(track.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val artistLabel = label(track.artist, 14f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        if (track.artistId != null) {
            artistLabel.setOnClickListener {
                showArtist(track.artistId, track.artist, track.artworkLarge)
            }
        }
        text.addView(artistLabel)
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        // No source badges in rows (product decision, 2026-11-06):
        // Track.source is still tracked internally for playback
        // resolution, radio and downloads, just never displayed.
        // Downloaded badge: set membership when the list builder
        // snapshotted the keys (S6), single stat-check otherwise.
        val isDown = if (dlKeys != null) {
            Downloads.key(track) in dlKeys
        } else {
            Downloads.isDownloaded(this, track)
        }
        if (isDown) {
            val doneIcon = icon(R.drawable.ic_downloaded, accent)
            val dLp = LinearLayout.LayoutParams(dp(19), dp(19))
            dLp.marginStart = dp(8)
            row.addView(doneIcon, dLp)
        }
        val isCurrent = track.id == current?.id && track.source == current?.source
        if (isCurrent && isPlayingSafe()) {
            // Playing indicator only while actually playing — the same
            // single source of truth as the mini player.
            row.addView(visualizer())
        } else if (Downloads.isActive(track)) {
            // In-flight download: a spinner stands in for the ⋯ menu
            // (the menu stays reachable by long-press). Static at
            // render time; the Downloads tab carries live progress.
            val spin = ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(accent)
            }
            row.addView(spin, LinearLayout.LayoutParams(dp(22), dp(22)))
        } else {
            val moreIcon = icon(R.drawable.ic_more, Color.argb(115, 255, 255, 255)).apply {
                setOnClickListener { openMenu() }
            }
            row.addView(moreIcon, LinearLayout.LayoutParams(dp(28), dp(28)))
        }
        target.addView(row)
    }

    // ---------------------------------------------------------------- youtube music screens

    /** Compact "ClassName: message" for on-screen diagnostics. */
    private fun shortErr(t: Throwable): String {
        val msg = t.message?.replace('\n', ' ')?.trim().orEmpty()
        val cls = t.javaClass.simpleName
        return if (msg.isEmpty()) cls else "$cls: ${msg.take(140)}"
    }

    /** Visible failure line: a dead YouTube section says why, in the error color. */
    private fun errorLine(text: String): TextView {
        val tv = label(text, 13f, errorColor)
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.topMargin = dp(14)
        tv.layoutParams = lp
        return tv
    }

    /**
     * The shared error-state Retry (0.6.13): a PROMINENT
     * accent pill — 48dp tall, generous horizontal padding,
     * white bold label. The pre-0.6.13 retry was a small
     * text-sized pill that read as a caption, not a button.
     */
    private fun retryButton(onClick: () -> Unit): TextView =
        label("Retry", 15f, Color.WHITE, boldTf).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(28), 0, dp(28), 0)
            background = GradientDrawable().apply {
                setColor(accent)
                cornerRadius = dp(999).toFloat()
            }
            isClickable = true
            setOnClickListener { onClick() }
            MotionPress.attach(this, primary = true) { springsOff() }
        }

    /** True when the device has no internet-capable network
     *  (0.6.13): drives the No Internet page. A SecurityException
     *  or a missing service reads as ONLINE — the page loaders'
     *  own errors remain the fallback signal. */
    private fun isOffline(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return try {
            val net = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(net) ?: return true
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The interactive No Internet page (0.6.13): shown wherever
     * a network screen fails while the device is offline.
     * Signal icon in a surface disc (soft pulse while waiting,
     * stilled by Reduce Motion), honest copy that downloads
     * still play, a Retry that re-tests before re-running the
     * screen's loader, a shortcut to Downloads, and a Wi-Fi
     * settings link. While the view is attached it listens for
     * the network coming back and auto-retries ~600ms after it
     * does; the callback unregisters on detach and is guarded
     * against firing into a dead screen.
     */
    private fun offlineStateView(onRetry: () -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(44), dp(24), dp(32))
        }
        val disc = FrameLayout(this).apply { background = solidBg(999f, surface) }
        val iconView = icon(R.drawable.ic_signal, white75)
        disc.addView(iconView, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        box.addView(disc, LinearLayout.LayoutParams(dp(76), dp(76)))
        val title = label("No internet connection", 18f, Color.WHITE, boldTf).apply {
            gravity = Gravity.CENTER
        }
        val titleLp = LinearLayout.LayoutParams(-1, -2)
        titleLp.topMargin = dp(18)
        box.addView(title, titleLp)
        val sub = label(
            "Your downloaded songs still play. Check your connection and try again.",
            14f, white50
        ).apply { gravity = Gravity.CENTER }
        val subLp = LinearLayout.LayoutParams(-1, -2)
        subLp.topMargin = dp(6)
        box.addView(sub, subLp)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val aLp = LinearLayout.LayoutParams(-1, -2)
        aLp.topMargin = dp(22)
        actions.layoutParams = aLp
        actions.addView(retryButton {
            sub.text = "Checking connection…"
            box.postDelayed({
                if (!box.isAttachedToWindow || isFinishing || isDestroyed) {
                    return@postDelayed
                }
                if (isOffline()) {
                    sub.text = "Still offline — check your connection and try again."
                } else {
                    onRetry()
                }
            }, 650)
        })
        val dlBtn = pillButton("Downloads", filled = false) {
            setActiveTab("Downloads")
            showDownloads()
        }
        val dlLp = LinearLayout.LayoutParams(dp(150), dp(48))
        dlLp.marginStart = dp(12)
        actions.addView(dlBtn, dlLp)
        box.addView(actions)
        val wifi = label("Wi-Fi settings", 14.5f, accent, semiboldTf).apply {
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(
                        this@MainActivity, "Couldn't open Wi-Fi settings",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        val wLp = LinearLayout.LayoutParams(-2, -2)
        wLp.topMargin = dp(10)
        box.addView(wifi, wLp)
        // Live recovery + pulse, bound to the view's attachment:
        // both die with the view, so a navigated-away page can
        // neither leak a callback nor retry into a dead screen.
        var pulse: ValueAnimator? = null
        var netCallback: ConnectivityManager.NetworkCallback? = null
        var recovered = false
        box.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (!springsOff()) {
                    pulse = ValueAnimator.ofFloat(0.45f, 1f).apply {
                        duration = 1300
                        repeatCount = ValueAnimator.INFINITE
                        repeatMode = ValueAnimator.REVERSE
                        addUpdateListener { iconView.alpha = it.animatedValue as Float }
                        start()
                    }
                }
                val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        runOnUiThread {
                            if (recovered || isFinishing || isDestroyed ||
                                !box.isAttachedToWindow
                            ) {
                                return@runOnUiThread
                            }
                            recovered = true
                            sub.text = "Back online"
                            box.postDelayed({
                                if (box.isAttachedToWindow && !isDestroyed) onRetry()
                            }, 600)
                        }
                    }
                }
                netCallback = cb
                try {
                    cm.registerNetworkCallback(
                        NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build(),
                        cb
                    )
                } catch (_: Exception) {
                    netCallback = null
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                pulse?.cancel()
                pulse = null
                val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                val cb = netCallback
                netCallback = null
                if (cm != null && cb != null) {
                    try {
                        cm.unregisterNetworkCallback(cb)
                    } catch (_: Exception) {
                    }
                }
            }
        })
        return box
    }

    /**
     * Page-level load failure (0.6.13 rework): PLAIN copy only —
     * raw exception text, class names and JSON never reach the
     * screen (the raw error goes to the log instead), the Retry
     * is the shared prominent button, and when the device is
     * offline the interactive No Internet page takes over.
     */
    private fun addPageError(box: LinearLayout, what: String, err: String?, retry: () -> Unit) {
        if (!err.isNullOrEmpty()) {
            android.util.Log.e("PageLoad", "$what failed: $err")
        }
        if (isOffline()) {
            box.addView(offlineStateView(retry))
            return
        }
        val human = when {
            err.isNullOrEmpty() -> "This page isn't available right now."
            err.contains("HTTP 400") || err.contains("HTTP 404") ->
                "This page isn't available right now."
            err.contains("UnknownHost") || err.contains("Socket") ||
                err.contains("Connect") || err.contains("IO") ->
                "Couldn't load this. Check your connection and try again."
            else -> "Couldn't load this page. Try again in a moment."
        }
        box.addView(label(human, 15f, white75))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.topMargin = dp(16)
        row.layoutParams = lp
        row.addView(retryButton { retry() })
        box.addView(row)
    }

    /** Small source-status line (counts, fallback notes). */
    private fun statusLine(text: String): TextView {
        val tv = label(text, 12.5f, white50)
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.topMargin = dp(12)
        tv.layoutParams = lp
        return tv
    }

    /** Clips a view to a circle with the placeholder fill behind art. */
    private fun circularClip(v: View) {
        v.background = GradientDrawable().apply {
            setColor(placeholder)
            shape = GradientDrawable.OVAL
        }
        v.clipToOutline = true
    }

    private fun artistResultRow(artist: YtmArtistRef): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            rippleRect()
            setOnClickListener { showArtist(artist.id, artist.name, artist.artworkLarge) }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            circularClip(this)
        }
        ArtworkLoader.load(artist.artworkSmall ?: artist.artworkLarge, img, null, dp(46))
        row.addView(img, LinearLayout.LayoutParams(dp(46), dp(46)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        text.addView(label(artist.name, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        text.addView(label(artist.meta ?: "Artist", 14f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun albumResultRow(album: YtmAlbumRef): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            rippleRect()
            setOnClickListener { showAlbum(album) }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 9)
        }
        ArtworkLoader.load(album.artworkSmall ?: album.artworkLarge, img, null, dp(52))
        row.addView(img, LinearLayout.LayoutParams(dp(52), dp(52)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(album.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val sub = listOf(album.artist, album.year ?: "")
            .filter { it.isNotEmpty() }.joinToString(" • ")
        text.addView(label(sub.ifEmpty { "Album" }, 14.5f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    /** Horizontal card row for an artist's albums / singles. */
    private fun albumCardRow(items: List<YtmAlbumRef>): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        items.forEach { album ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener { showAlbum(album) }
            }
            val boxLp = LinearLayout.LayoutParams(dp(132), -2)
            boxLp.marginEnd = dp(14)
            box.layoutParams = boxLp
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                roundedClip(this, 12)
            }
            ArtworkLoader.load(
                sizedArtwork(album.artworkLarge ?: album.artworkSmall, 540), img,
                album.artworkSmall, dp(132)
            )
            box.addView(img, LinearLayout.LayoutParams(dp(132), dp(132)))
            box.addView(label(album.title, 14f, Color.WHITE, semiboldTf).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(7)
                layoutParams = lp
            })
            box.addView(label(album.year ?: "", 12.5f, white50))
            row.addView(box)
        }
        scroll.addView(row)
        return scroll
    }

    /** Horizontal circle row: chart artists / related artists. */
    private fun artistCircleRow(artists: List<YtmArtistRef>): HorizontalScrollView {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(2))
        }
        artists.forEach { artist ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setOnClickListener { showArtist(artist.id, artist.name, artist.artworkLarge) }
            }
            val boxLp = LinearLayout.LayoutParams(dp(104), -2)
            boxLp.marginEnd = dp(12)
            box.layoutParams = boxLp
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                circularClip(this)
            }
            ArtworkLoader.load(
                sizedArtwork(artist.artworkLarge ?: artist.artworkSmall, 340), img,
                artist.artworkSmall, dp(92)
            )
            box.addView(img, LinearLayout.LayoutParams(dp(92), dp(92)))
            box.addView(label(artist.name, 13f, Color.WHITE, mediumTf).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                val lp = LinearLayout.LayoutParams(-1, -2)
                lp.topMargin = dp(7)
                layoutParams = lp
            })
            row.addView(box)
        }
        scroll.addView(row)
        return scroll
    }

    private fun showArtist(artistId: String, fallbackName: String? = null, fallbackArt: String? = null) {
        pushNav("artist:$artistId") { showArtist(artistId, fallbackName, fallbackArt) }
        saveCurrentRoot()
        searchEpoch++
        val gen = ++generation
        content.removeAllViews()
        addScreenBackArrow()
        // Skeleton mirroring the artist page: banner, then rows.
        content.addView(skelBlock(232, 16))
        skelRows(content, 5)
        executor.execute {
            var page: YtmArtistPage? = null
            var err: String? = null
            try {
                page = YtmApi.artistPage(artistId)
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            // HTTP 400 fallback (0.6.13): some artist ids that
            // search hands out are rejected by the browse call
            // (invalid argument) — the page is then built from
            // SEARCH instead: the artist's own tracks become the
            // page's song list and the normal render below runs
            // unchanged. Only a fallback that also comes back
            // empty falls through to the error state.
            if (page == null && err?.contains("HTTP 400") == true &&
                !fallbackName.isNullOrBlank()
            ) {
                try {
                    val found = YoutubeSource.searchSongs(fallbackName).tracks
                    val own = found.filter {
                        it.artist.contains(fallbackName, ignoreCase = true)
                    }
                    val tracks = (if (own.isNotEmpty()) own else found).take(20)
                    if (tracks.isNotEmpty()) {
                        page = YtmArtistPage(
                            id = artistId,
                            name = fallbackName,
                            artworkSmall = fallbackArt ?: tracks.first().artworkSmall,
                            artworkLarge = fallbackArt ?: tracks.first().artworkLarge,
                            topSongs = tracks
                        )
                        err = null
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("ArtistPage", "search fallback failed: $t")
                }
            }
            runOnUiThread {
                if (gen != generation || isFinishing || isDestroyed) return@runOnUiThread
                clearSkeletons()
                content.removeAllViews()
                addScreenBackArrow()
                val p = page
                if (p == null) {
                    content.addView(label(fallbackName ?: "Artist", 30f, Color.WHITE, boldTf))
                    addPageError(content, "artist page", err) {
                        showArtist(artistId, fallbackName, fallbackArt)
                    }
                    return@runOnUiThread
                }
                val banner = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(20, 20, 23))
                        cornerRadius = dp(16).toFloat()
                    }
                    clipToOutline = true
                }
                val bannerLp = LinearLayout.LayoutParams(-1, dp(232))
                bannerLp.topMargin = dp(10)
                banner.layoutParams = bannerLp
                val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                ArtworkLoader.load(
                    headerArtUrl(p.artworkLarge ?: fallbackArt, p.artworkSmall), img,
                    p.artworkSmall ?: fallbackArt, resources.displayMetrics.widthPixels
                )
                banner.addView(img, FrameLayout.LayoutParams(-1, -1))
                val shade = View(this).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.TRANSPARENT, Color.argb(199, 0, 0, 0))
                    )
                }
                banner.addView(shade, FrameLayout.LayoutParams(-1, -1))
                val labels = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), 0, dp(16), dp(13))
                }
                labels.addView(label(p.name, 27f, Color.WHITE, boldTf).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                val subs = p.subscribers
                if (!subs.isNullOrEmpty()) {
                    labels.addView(
                        label(
                            if (subs.contains("subscriber", ignoreCase = true)) subs else "$subs subscribers",
                            13.5f, white75
                        )
                    )
                }
                banner.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
                content.addView(banner)
                // About block (0.6.17): the artist's own
                // description, when YouTube Music carries one.
                // Absent data hides the block entirely.
                val aboutText = p.description
                if (!aboutText.isNullOrBlank()) {
                    content.addView(sectionTitle("About"))
                    content.addView(label(aboutText, 14f, white75).apply {
                        setLineSpacing(0f, 1.2f)
                    })
                }
                if (p.topSongs.isNotEmpty()) {
                    // Play / Shuffle pill pair with Top Songs (spec §11.1).
                    val actions = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                    }
                    val aLp = LinearLayout.LayoutParams(-1, -2)
                    aLp.topMargin = dp(18)
                    actions.layoutParams = aLp
                    val playPill = pillButton("Play", filled = true) {
                        setPlayContext("Artist", p.name)
                        setQueue(p.topSongs)
                        play(p.topSongs.first())
                    }
                    actions.addView(playPill, LinearLayout.LayoutParams(dp(120), dp(40)))
                    val shufflePill = pillButton("Shuffle", filled = false) {
                        shuffleOn = true
                        setPlayContext("Artist", p.name)
                        setQueue(p.topSongs)
                        refreshTransportStates()
                        play(p.topSongs[playOrder.firstOrNull() ?: 0])
                    }
                    val sLp = LinearLayout.LayoutParams(dp(120), dp(40))
                    sLp.marginStart = dp(12)
                    actions.addView(shufflePill, sLp)
                    content.addView(actions)
                    content.addView(sectionTitle("Top Songs"))
                    addRows(p.topSongs, withHairlines = true, queueContext = p.topSongs, contextLabel = "Artist" to p.name)
                }
                if (p.singles.isNotEmpty()) {
                    content.addView(sectionTitle("Singles & EPs"))
                    content.addView(albumCardRow(p.singles))
                }
                if (p.albums.isNotEmpty()) {
                    content.addView(sectionTitle("Albums"))
                    content.addView(albumCardRow(p.albums))
                }
                if (p.related.isNotEmpty()) {
                    content.addView(sectionTitle("Fans Might Also Like"))
                    content.addView(artistCircleRow(p.related))
                }
                if (p.topSongs.isEmpty() && p.singles.isEmpty() && p.albums.isEmpty() && p.related.isEmpty()) {
                    content.addView(label("Nothing here yet.", 15f, white50).apply {
                        setPadding(0, dp(18), 0, 0)
                    })
                }
            }
        }
    }

    private fun showAlbum(ref: YtmAlbumRef) {
        pushNav("album:${ref.id}") { showAlbum(ref) }
        saveCurrentRoot()
        searchEpoch++
        val gen = ++generation
        content.removeAllViews()
        addScreenBackArrow()
        // Skeleton mirroring the album page: header art, then rows.
        content.addView(skelBlock(150, 12))
        skelRows(content, 6)
        executor.execute {
            var page: YtmAlbumPage? = null
            var err: String? = null
            try {
                page = YtmApi.albumPage(ref)
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            runOnUiThread {
                if (gen != generation || isFinishing || isDestroyed) return@runOnUiThread
                clearSkeletons()
                content.removeAllViews()
                addScreenBackArrow()
                val p = page
                if (p == null) {
                    content.addView(label(ref.title, 26f, Color.WHITE, boldTf))
                    addPageError(content, "album", err) { showAlbum(ref) }
                    return@runOnUiThread
                }
                val head = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                val art = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    roundedClip(this, 12)
                    elevation = dp(18).toFloat()
                }
                ArtworkLoader.load(
                    headerArtUrl(p.artworkLarge ?: ref.artworkLarge, ref.artworkSmall), art,
                    ref.artworkSmall, dp(200)
                )
                val artLp = LinearLayout.LayoutParams(dp(200), dp(200))
                artLp.topMargin = dp(14)
                head.addView(art, artLp)
                head.addView(label(p.title, 20f, Color.WHITE, boldTf).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    val lp = LinearLayout.LayoutParams(-1, -2)
                    lp.topMargin = dp(16)
                    layoutParams = lp
                })
                if (p.artist.isNotEmpty()) {
                    val artistTv = label(p.artist, 17f, accent, mediumTf).apply {
                        gravity = Gravity.CENTER
                    }
                    if (p.artistId != null) {
                        artistTv.setOnClickListener { showArtist(p.artistId, p.artist, null) }
                    }
                    head.addView(artistTv)
                }
                if (!p.year.isNullOrEmpty()) {
                    head.addView(label(p.year, 13f, white50).apply { gravity = Gravity.CENTER })
                }
                content.addView(head)
                if (p.tracks.isNotEmpty()) {
                    // Action row (spec §12.1): circular Shuffle | wide
                    // Play pill | circular Download, centered.
                    val actions = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                    }
                    val aLp = LinearLayout.LayoutParams(-1, -2)
                    aLp.topMargin = dp(18)
                    aLp.bottomMargin = dp(6)
                    actions.layoutParams = aLp
                    val shuffleBtn = icon(R.drawable.ic_shuffle, Color.WHITE).apply {
                        background = solidBg(999f, surface2)
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        setOnClickListener {
                            shuffleOn = true
                            setPlayContext("Album", p.title)
                            setQueue(p.tracks)
                            refreshTransportStates()
                            play(p.tracks[playOrder.firstOrNull() ?: 0])
                        }
                    }
                    actions.addView(shuffleBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
                    val playAll = pillButton("Play", filled = true) {
                        setPlayContext("Album", p.title)
                        setQueue(p.tracks)
                        play(p.tracks.first())
                    }
                    val playLp = LinearLayout.LayoutParams(dp(132), dp(40))
                    playLp.setMargins(dp(14), 0, dp(14), 0)
                    actions.addView(playAll, playLp)
                    val pageDlKeys = Downloads.downloadedKeys(this)
                    val allDown = p.tracks.all { Downloads.key(it) in pageDlKeys }
                    val dlBtn = icon(
                        if (allDown) R.drawable.ic_downloaded else R.drawable.ic_download,
                        if (allDown) accent else Color.WHITE
                    ).apply {
                        background = solidBg(999f, surface2)
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        setOnClickListener {
                            // 0.6.11: one summary toast via the
                            // shared helper (was a toast per track).
                            downloadAllTracks(p.tracks, p.title)
                        }
                    }
                    actions.addView(dlBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
                    content.addView(actions)
                    addRowsChunked(
                        p.tracks, content,
                        queueContext = p.tracks,
                        contextLabel = "Album" to p.title,
                        alive = { gen == generation }
                    )
                } else {
                    content.addView(label("No tracks listed for this album.", 15f, white50).apply {
                        setPadding(0, dp(18), 0, 0)
                    })
                }
            }
        }
    }

    // ------------------------------------------------- moods & remote playlists

    /**
     * Fills [box] with the Moods & Genres browse: grouped chips,
     * each opening that category's playlist list. Shared by the
     * Search screen and the Library's Moods tile. Skeleton chip
     * rows while the catalog answers — never a bare loading text.
     */
    private fun renderMoodsInto(box: LinearLayout, gen: Int, audiusHint: String) {
        box.removeAllViews()
        if (sourceMode() == "audius") {
            box.addView(label(audiusHint, 14.5f, white50))
            return
        }
        repeat(3) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(10))
            }
            val a = skelBlock(42, 999)
            (a.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0; weight = 1f; marginEnd = dp(10)
            }
            val b = skelBlock(42, 999)
            (b.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0; weight = 1f
            }
            row.addView(a)
            row.addView(b)
            box.addView(row)
        }
        executor.execute {
            var cats: List<YtmMoodCategory>? = null
            var err: String? = null
            try {
                cats = YtmApi.moodCategories()
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            runOnUiThread {
                if (gen != generation || isFinishing || isDestroyed) return@runOnUiThread
                box.removeAllViews()
                clearSkeletons()
                val list = cats
                if (list == null || list.isEmpty()) {
                    // 0.6.13: plain copy on screen; the raw
                    // error (or its absence) goes to the log.
                    android.util.Log.e("Moods", "unavailable: ${err ?: "empty response"}")
                    if (isOffline()) {
                        box.addView(offlineStateView { renderMoodsInto(box, gen, audiusHint) })
                    } else {
                        box.addView(errorLine("Moods unavailable right now."))
                    }
                } else {
                    var lastGroup: String? = null
                    var chipRow: LinearLayout? = null
                    var inRow = 0
                    list.forEach { cat ->
                        if (cat.group != lastGroup) {
                            lastGroup = cat.group
                            chipRow = null
                            inRow = 0
                            if (cat.group.isNotEmpty()) {
                                box.addView(label(cat.group, 15f, Color.WHITE, semiboldTf).apply {
                                    val lp = LinearLayout.LayoutParams(-1, -2)
                                    lp.topMargin = dp(16)
                                    lp.bottomMargin = dp(8)
                                    layoutParams = lp
                                })
                            }
                        }
                        if (chipRow == null || inRow >= 2) {
                            chipRow = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding(0, 0, 0, dp(10))
                            }
                            box.addView(chipRow)
                            inRow = 0
                        }
                        val chip = label(cat.name, 14f, Color.WHITE, mediumTf).apply {
                            gravity = Gravity.CENTER
                            background = solidBg(999f, surface2)
                            setPadding(dp(10), dp(10), dp(10), dp(10))
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            isClickable = true
                            setOnClickListener { showMoodPlaylists(cat) }
                        }
                        val cLp = LinearLayout.LayoutParams(0, -2, 1f)
                        if (inRow == 0) cLp.marginEnd = dp(10)
                        chipRow.addView(chip, cLp)
                        inRow++
                    }
                }
            }
        }
    }

    /** Playlists inside one mood/genre category (real browse via
     *  FEmusic_moods_and_genres_category, not a search). */
    private fun showMoodPlaylists(cat: YtmMoodCategory) {
        pushNav("mood:${cat.params}") { showMoodPlaylists(cat) }
        val gen = ++generation
        beginScreen(cat.name, showAvatar = false)
        val skelBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(skelBox)
        skelRows(skelBox, 6)
        executor.execute {
            var list: List<YtmPlaylistRef>? = null
            var err: String? = null
            try {
                list = YtmApi.moodPlaylists(cat)
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            runOnUiThread {
                if (gen != generation || isFinishing || isDestroyed) return@runOnUiThread
                clearSkeletons()
                content.removeView(skelBox)
                val l = list
                if (l == null) {
                    addPageError(content, "category page", err) { showMoodPlaylists(cat) }
                    return@runOnUiThread
                }
                l.forEachIndexed { i, ref ->
                    if (i > 0) content.addView(hairline())
                    content.addView(ytmPlaylistRow(ref))
                }
            }
        }
    }

    private fun ytmPlaylistRow(ref: YtmPlaylistRef): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            rippleRect()
            setOnClickListener { showYtmPlaylist(ref) }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 9)
        }
        ArtworkLoader.load(ref.artworkSmall ?: ref.artworkLarge, img)
        row.addView(img, LinearLayout.LayoutParams(dp(52), dp(52)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(ref.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (ref.subtitle.isNotEmpty()) {
            text.addView(label(ref.subtitle, 14.5f, white50).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    /** A remote (YouTube Music) playlist page: artwork header,
     *  Play + Shuffle, full playable track list — same shape as the
     *  album page. */
    private fun showYtmPlaylist(ref: YtmPlaylistRef) {
        pushNav("ytplaylist:${ref.id}") { showYtmPlaylist(ref) }
        saveCurrentRoot()
        searchEpoch++
        val gen = ++generation
        visibleScreen = "YtmPlaylist"
        content.removeAllViews()
        addScreenBackArrow()
        // Skeleton mirroring the playlist page: header, then rows.
        content.addView(skelBlock(150, 12))
        skelRows(content, 6)
        executor.execute {
            var list: List<Track>? = null
            var err: String? = null
            try {
                list = YtmApi.browsePlaylistTracks(ref.id)
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            runOnUiThread {
                if (gen != generation || isFinishing || isDestroyed) return@runOnUiThread
                clearSkeletons()
                content.removeAllViews()
                addScreenBackArrow()
                val tracks = list
                if (tracks == null) {
                    content.addView(label(ref.title, 26f, Color.WHITE, boldTf))
                    addPageError(content, "playlist", err) { showYtmPlaylist(ref) }
                    return@runOnUiThread
                }
                val head = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                val art = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    roundedClip(this, 12)
                    elevation = dp(18).toFloat()
                }
                ArtworkLoader.load(
                    headerArtUrl(ref.artworkLarge, ref.artworkSmall), art,
                    ref.artworkSmall, dp(200)
                )
                val artLp = LinearLayout.LayoutParams(dp(200), dp(200))
                artLp.topMargin = dp(14)
                head.addView(art, artLp)
                head.addView(label(ref.title, 20f, Color.WHITE, boldTf).apply {
                    gravity = Gravity.CENTER
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    val lp = LinearLayout.LayoutParams(-1, -2)
                    lp.topMargin = dp(16)
                    layoutParams = lp
                })
                if (ref.subtitle.isNotEmpty()) {
                    head.addView(label(ref.subtitle, 13.5f, white50).apply {
                        gravity = Gravity.CENTER
                    })
                }
                head.addView(label("${tracks.size} tracks", 13f, white50).apply {
                    gravity = Gravity.CENTER
                })
                content.addView(head)
                if (tracks.isEmpty()) {
                    // 0.6.13 audit fix (HIGH): an EMPTY playlist
                    // used to build Play/Shuffle buttons whose
                    // handlers dereference tracks.first() /
                    // tracks[playOrder…] — a guaranteed crash.
                    // Mirror showAlbum's guard: a plain
                    // "No tracks" state and no actions at all.
                    content.addView(label("No tracks", 15f, white50).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(22), 0, 0)
                    })
                    return@runOnUiThread
                }
                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                val aLp = LinearLayout.LayoutParams(-1, -2)
                aLp.topMargin = dp(18)
                aLp.bottomMargin = dp(6)
                actions.layoutParams = aLp
                val shuffleBtn = icon(R.drawable.ic_shuffle, Color.WHITE).apply {
                    background = solidBg(999f, surface2)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener {
                        shuffleOn = true
                        setPlayContext("Playlist", ref.title)
                        setQueue(tracks)
                        refreshTransportStates()
                        play(tracks[playOrder.firstOrNull() ?: 0])
                    }
                }
                actions.addView(shuffleBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
                val playAll = pillButton("Play", filled = true) {
                    setPlayContext("Playlist", ref.title)
                    setQueue(tracks)
                    play(tracks.first())
                }
                val playLp = LinearLayout.LayoutParams(dp(132), dp(40))
                playLp.setMargins(dp(14), 0, dp(14), 0)
                actions.addView(playAll, playLp)
                content.addView(actions)
                addRowsChunked(
                    tracks, content,
                    queueContext = tracks,
                    contextLabel = "Playlist" to ref.title,
                    alive = { gen == generation }
                )
            }
        }
    }

    // ---------------------------------------------------------------- now playing

    private fun buildNowPlaying(root: FrameLayout) {
        nowPlaying = FrameLayout(this).apply {
            visibility = View.GONE
        }
        npAmbient = View(this).apply { background = npGradient(null) }
        nowPlaying.addView(npAmbient, FrameLayout.LayoutParams(-1, -1))

        // 0.6.1: the scroll view is drag-aware — a downward drag
        // from the header/artwork zone at scroll-top drags the
        // whole panel toward dismissal (NpScrollView owns the
        // gesture rules; these lambdas own the panel).
        npScroll = NpScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
        }
        val scroll = npScroll
        npScroll.zoneTest = { y ->
            ::npArtwork.isInitialized &&
                y <= ((npArtwork.parent as? View)?.bottom ?: npArtwork.bottom).toFloat()
        }
        npScroll.onDrag = { dy -> onNpDrag(dy) }
        npScroll.onDragEnd = { dy, v -> onNpDragEnd(dy, v) }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(44), dp(24), dp(40))
        }
        scroll.addView(inner, LinearLayout.LayoutParams(-1, -2))
        nowPlaying.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        npCloseBtn = icon(R.drawable.ic_chevron_down, Color.WHITE).apply {
            contentDescription = "Close player"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { hideNowPlaying() }
        }
        topBar.addView(npCloseBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        val contextBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        npContextKindLabel = label("", 10.5f, white55, semiboldTf).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        npContextNameLabel = label("", 13.5f, Color.WHITE, semiboldTf).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        contextBox.addView(npContextKindLabel)
        contextBox.addView(npContextNameLabel)
        topBar.addView(contextBox, LinearLayout.LayoutParams(0, -2, 1f))
        val npMore = icon(R.drawable.ic_more, Color.WHITE).apply {
            contentDescription = "More options"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { showNpMenu() }
        }
        topBar.addView(npMore, LinearLayout.LayoutParams(dp(48), dp(48)))
        inner.addView(topBar)

        val artSize = resources.displayMetrics.widthPixels - dp(48)
        npArtwork = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 8)
            // 0.6.3 (audit S9): the real-time elevation shadow
            // (dp(24) — a full-screen blur pass under the hero on
            // every frame) is replaced by a static edge-light
            // ring drawn as the view's foreground: zero shadow
            // rendering, same "lifted card" read.
            foreground = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
        }
        val artWrap = FrameLayout(this)
        val artShadow = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(110, 0, 0, 0))
                cornerRadius = dp(8).toFloat()
            }
        }
        val shadowLp = FrameLayout.LayoutParams(artSize - dp(12), artSize - dp(12))
        shadowLp.leftMargin = dp(6)
        shadowLp.topMargin = dp(12)
        artWrap.addView(artShadow, shadowLp)
        artWrap.addView(npArtwork, FrameLayout.LayoutParams(artSize, artSize))
        val artLp = LinearLayout.LayoutParams(artSize, artSize)
        artLp.topMargin = dp(24)
        inner.addView(artWrap, artLp)

        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val metaLp = LinearLayout.LayoutParams(-1, -2)
        metaLp.topMargin = dp(28)
        meta.layoutParams = metaLp
        val metaText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        npTitle = label("", 20f, Color.WHITE, boldTf).apply {
            // 0.6.16: two lines before the ellipsis — long titles
            // ("Open Secret Bibek kothay", "snakelike (the stars
            // collide)") were cut mid-word on one line in Arz's
            // 0.6.15 recording while the mini player showed them
            // in full.
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        npArtist = label("", 15f, white55).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            setOnClickListener {
                val t = current
                if (t?.artistId != null) {
                    hideNowPlaying()
                    showArtist(t.artistId, t.artist, t.artworkLarge)
                }
            }
        }
        metaText.addView(npTitle)
        metaText.addView(npArtist)
        meta.addView(metaText, LinearLayout.LayoutParams(0, -2, 1f))
        npHeartBtn = icon(R.drawable.ic_heart_outline, white55).apply {
            contentDescription = "Favorite"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { toggleFavorite() }
        }
        meta.addView(npHeartBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        inner.addView(meta)

        // Playback failure surface: when a track cannot play, the real
        // reason (resolver outcomes, player error codes) is printed
        // here and stays on screen, instead of only flashing a generic
        // toast (v4's Dai Dai screenshot: toast, 0:00, no diagnosis).
        npError = label("", 13f, errorColor).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        inner.addView(npError, LinearLayout.LayoutParams(-1, -2))

        npSeek = styledSeek(R.drawable.seek_thumb).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        // Elapsed follows the thumb; the right-hand
                        // label is the TOTAL and never moves (inspo).
                        npElapsed.text = fmt(progress)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    seeking = true
                    sb?.let { tick(it) }
                    // 0.6.9: the scrubber grows while dragging — a
                    // larger thumb drawable (18dp vs the resting
                    // 14dp, ~1.3x) plus a subtle spring swell of
                    // the bar itself; both spring/snap back on
                    // release. (A SeekBar thumb is a drawable, not
                    // a view, so the growth is a thumb swap eased
                    // by the bar's own scale spring.)
                    sb?.thumb = getDrawable(R.drawable.seek_thumb_big)
                    if (sb != null) {
                        Springs.animate(
                            sb, DynamicAnimation.SCALE_Y, 1.12f,
                            0.70f, 900f, instant = springsOff()
                        )
                    }
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    seeking = false
                    sb?.thumb = getDrawable(R.drawable.seek_thumb)
                    if (sb != null) {
                        Springs.animate(
                            sb, DynamicAnimation.SCALE_Y, 1f,
                            0.70f, 900f, instant = springsOff()
                        )
                    }
                    player?.seekTo((sb?.progress ?: 0).toLong())
                    updateNpLyricLine()
                }
            })
        }
        val seekLp = LinearLayout.LayoutParams(-1, dp(22))
        seekLp.topMargin = dp(24)
        inner.addView(npSeek, seekLp)
        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        npElapsed = label("0:00", 11.5f, white55).apply {
            fontFeatureSettings = "tnum"
        }
        npRemaining = label("-0:00", 11.5f, white55).apply {
            fontFeatureSettings = "tnum"
        }
        times.addView(npElapsed, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(npRemaining)
        inner.addView(times)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val controlsLp = LinearLayout.LayoutParams(-1, -2)
        controlsLp.topMargin = dp(14)
        controls.layoutParams = controlsLp
        fun transportToggle(
            res: Int, desc: String, onClick: () -> Unit
        ): Pair<LinearLayout, Pair<ImageView, View>> {
            val btn = icon(res, white55).apply {
                contentDescription = desc
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener { onClick() }
            }
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
                visibility = View.INVISIBLE
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            box.addView(btn, LinearLayout.LayoutParams(dp(48), dp(48)))
            val dotLp = LinearLayout.LayoutParams(dp(4), dp(4))
            dotLp.topMargin = dp(1)
            box.addView(dot, dotLp)
            return box to (btn to dot)
        }
        val (shuffleBox, shuffleParts) = transportToggle(
            R.drawable.ic_shuffle, "Shuffle"
        ) { toggleShuffle() }
        npShuffleBtn = shuffleParts.first
        npShuffleDot = shuffleParts.second
        val prevBtn = icon(R.drawable.ic_skip_prev, Color.WHITE).apply {
            contentDescription = "Previous track"
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { playPrevious() }
        }
        val playSlot = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }
        npPlayButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            setColorFilter(Color.BLACK)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(17), dp(17), dp(17), dp(17))
            isClickable = true
            isFocusable = true
            contentDescription = "Play"
            setOnClickListener { tick(this); togglePlayback() }
        }
        playSlot.addView(npPlayButton, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
        npBuffering = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = ColorStateList.valueOf(Color.BLACK)
        }
        playSlot.addView(npBuffering, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        val nextBtn = icon(R.drawable.ic_skip_next, Color.WHITE).apply {
            contentDescription = "Next track"
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { playNext() }
        }
        val (repeatBox, repeatParts) = transportToggle(
            R.drawable.ic_repeat, "Repeat"
        ) { toggleRepeat() }
        npRepeatBtn = repeatParts.first
        npRepeatDot = repeatParts.second
        controls.addView(shuffleBox, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(prevBtn, LinearLayout.LayoutParams(0, dp(64), 1f))
        controls.addView(playSlot, LinearLayout.LayoutParams(dp(64), dp(64)))
        controls.addView(nextBtn, LinearLayout.LayoutParams(0, dp(64), 1f))
        controls.addView(repeatBox, LinearLayout.LayoutParams(0, -2, 1f))
        inner.addView(controls)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bottomLp = LinearLayout.LayoutParams(-1, -2)
        bottomLp.topMargin = dp(18)
        bottomRow.layoutParams = bottomLp
        npSleepBtn = icon(R.drawable.ic_sleep, white55).apply {
            contentDescription = "Sleep timer"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { showSleepMenu() }
        }
        bottomRow.addView(npSleepBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        bottomRow.addView(View(this), LinearLayout.LayoutParams(0, dp(40), 1f))
        val npShareBtn = icon(R.drawable.ic_share, white55).apply {
            contentDescription = "Share"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { shareTrack(current) }
        }
        bottomRow.addView(npShareBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        val npQueueBtn = icon(R.drawable.ic_queue, white55).apply {
            contentDescription = "Queue"
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { showQueue() }
        }
        bottomRow.addView(npQueueBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        inner.addView(bottomRow)

        npSleepLabel = label("", 12.5f, white55).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val sleepLp = LinearLayout.LayoutParams(-1, -2)
        sleepLp.topMargin = dp(6)
        inner.addView(npSleepLabel, sleepLp)

        npLyricsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(20), dp(18), dp(20), dp(20))
            isClickable = true
            contentDescription = "Lyrics. Tap to expand."
            setOnClickListener { showLyrics() }
        }
        npLyricsCard.addView(label("Lyrics", 13f, Color.WHITE, boldTf))
        npLyricLine = label("", 20f, Color.WHITE, semiboldTf).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, 0)
        }
        npLyricsCard.addView(npLyricLine, LinearLayout.LayoutParams(-1, -2))
        val cardLp = LinearLayout.LayoutParams(-1, -2)
        cardLp.topMargin = dp(22)
        inner.addView(npLyricsCard, cardLp)

        MotionPress.attach(npPlayButton, primary = true) { springsOff() }
        listOf(
            prevBtn, nextBtn, npMore, npCloseBtn, npHeartBtn,
            npShuffleBtn, npRepeatBtn, npSleepBtn, npShareBtn, npQueueBtn
        ).forEach { MotionPress.attach(it, primary = false) { springsOff() } }

        npSheetDim = View(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            isClickable = true
        }
        root.addView(npSheetDim, FrameLayout.LayoutParams(-1, -1))
        val sheetLp = FrameLayout.LayoutParams(-1, -1)
        root.addView(nowPlaying, sheetLp)
    }

    /** Drag-to-dismiss in progress (0.6.9): the drag writes the
     *  morph progress directly — the panel, the mini fade and the
     *  content fade all follow the finger from the one value. Any
     *  settle spring is cancelled first; the release re-springs. */
    private fun onNpDrag(dy: Float) {
        npMorphSpring?.cancel()
        val h = nowPlaying.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        npMorph.value = (1f - dy / h).coerceIn(0f, 1f)
        applyNpMorph(npMorph.value)
    }

    /** Drag-to-dismiss release decision (0.6.1): past ~25% of the
     *  panel height, or a downward fling, completes the hide;
     *  anything shorter settles back open. Called by NpScrollView
     *  after a stolen gesture. 0.6.9: both outcomes are the morph
     *  spring now, not fixed-duration slides. */
    private fun onNpDragEnd(dy: Float, velocityY: Float) {
        if (nowPlaying.visibility != View.VISIBLE) return
        val h = nowPlaying.height
        val threshold = if (h > 0) h * 0.25f else dp(160).toFloat()
        if (dy >= threshold || velocityY > 900f) {
            hideNowPlaying()
        } else {
            settleNpMorph(1f)
        }
    }

    /** Renders one morph progress value (0.6.9). The panel rises
     *  from the mini player's end of the screen; the mini bar
     *  fades out across the FIRST half of the travel and the Now
     *  Playing content (scroll + close chevron) fades in across
     *  the SECOND half — one surface becoming the other, driven
     *  by the single value so spring, drag and instant paths can
     *  never disagree about where anything is. */
    private fun applyNpMorph(p: Float) {
        if (!::nowPlaying.isInitialized) return
        val h = nowPlaying.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        nowPlaying.translationY = (1f - p) * h
        if (::mini.isInitialized) {
            mini.alpha = 1f - (p / 0.5f).coerceIn(0f, 1f)
        }
        if (::npSheetDim.isInitialized) npSheetDim.alpha = p * 0.55f
        val contentAlpha = ((p - 0.5f) / 0.5f).coerceIn(0f, 1f)
        if (::npScroll.isInitialized) npScroll.alpha = contentAlpha
        if (::npCloseBtn.isInitialized) npCloseBtn.alpha = contentAlpha
    }

    /** Settles the morph to [target] (1 = open, 0 = closed) on
     *  the container spring (dampingRatio 0.95 / stiffness 350 —
     *  heavy, near-critically damped, the approved reference
     *  feel). Motion off resolves instantly. A settle to 0 hides
     *  the panel only when the spring actually comes to rest at
     *  the closed end (a mid-close re-open retargets the same
     *  spring, so the end listener re-checks the live target). */
    private fun settleNpMorph(target: Float) {
        npMorphTarget = target
        if (springsOff()) {
            npMorphSpring?.cancel()
            npMorph.value = target
            applyNpMorph(target)
            if (target == 0f) finishNpClose()
            return
        }
        val spring = npMorphSpring ?: Springs.valueSpring(npMorph, target, 0.95f, 350f)
            .also { s ->
                s.addUpdateListener { _, value, _ -> applyNpMorph(value) }
                s.addEndListener { _, canceled, _, _ ->
                    if (!canceled && npMorphTarget == 0f) finishNpClose()
                }
                npMorphSpring = s
            }
        spring.spring?.let {
            it.finalPosition = target
            it.dampingRatio = 0.95f
            it.stiffness = 350f
        }
        if (!spring.isRunning) spring.start()
    }

    /** The closed end state: panel hidden and every alpha the
     *  morph touched restored, so the shell underneath is exactly
     *  as it was before the player opened. */
    private fun finishNpClose() {
        if (!::nowPlaying.isInitialized) return
        nowPlaying.visibility = View.GONE
        nowPlaying.translationY = 0f
        if (::npSheetDim.isInitialized) {
            npSheetDim.visibility = View.GONE
            npSheetDim.alpha = 0f
        }
        if (::mini.isInitialized) mini.alpha = 1f
        if (::npScroll.isInitialized) npScroll.alpha = 1f
        if (::npCloseBtn.isInitialized) npCloseBtn.alpha = 1f
    }

    private fun styledSeek(thumbRes: Int): SeekBar = SeekBar(this).apply {
        progressDrawable = getDrawable(R.drawable.seek_progress)
        thumb = getDrawable(thumbRes)
        splitTrack = false
        setPadding(dp(7), 0, dp(7), 0)
    }

    private fun showNowPlaying() {
        ensureOverlays()
        val wasHidden = nowPlaying.visibility != View.VISIBLE
        nowPlaying.visibility = View.VISIBLE
        if (::npSheetDim.isInitialized) npSheetDim.visibility = View.VISIBLE
        refreshPlaybackUi()
        if (wasHidden) {
            // A fresh open starts the morph at the mini end; a
            // re-show while a close is still settling continues
            // from the live progress instead of snapping.
            if (npMorphSpring?.isRunning != true) npMorph.value = 0f
            applyNpMorph(npMorph.value)
        }
        // 0.6.9: the morph spring replaces the 300ms slide-up;
        // settleNpMorph resolves instantly when motion is off.
        settleNpMorph(1f)
    }

    private fun hideNowPlaying() {
        if (!::nowPlaying.isInitialized) return
        // 0.6.16: the lyrics overlay belongs to the player;
        // closing the player always takes it down too, so it
        // can never be left floating over the shell.
        hideLyrics()
        // 0.6.9: the morph spring replaces the 230ms slide-down;
        // finishNpClose hides the panel at the spring's rest.
        settleNpMorph(0f)
    }

    override fun onBackPressed() {
        when {
            ::menuOverlay.isInitialized && menuOverlay.visibility == View.VISIBLE -> hideMenu()
            ::queueOverlay.isInitialized && queueOverlay.visibility == View.VISIBLE -> hideQueue()
            // 0.6.16: the lyrics overlay sits in the back chain
            // ABOVE Now Playing (it was missing entirely, so Back
            // from lyrics closed the player underneath and left
            // the lyrics floating over the shell — the interleaved
            // Home+lyrics frame in Arz's 0.6.15 recording).
            ::lyricsOverlay.isInitialized && lyricsOverlay.visibility == View.VISIBLE -> hideLyrics()
            ::nowPlaying.isInitialized && nowPlaying.visibility == View.VISIBLE -> hideNowPlaying()
            // Content screens pop exactly one level (0.6.1
            // back-stack); at a tab root goBack() returns false
            // and the system behavior takes over, as before.
            goBack() -> Unit
            else -> super.onBackPressed()
        }
    }

    private fun updateProgress() {
        val p = player ?: return
        val dur = p.durationMs
        if (dur <= 0) return
        val pos = p.positionMs.coerceIn(0L, dur)
        // The mini player's thin progress line tracks playback even
        // while Now Playing is closed (it lives in the shell).
        val mini = (pos * 1000 / dur).toInt()
        if (mini != lastMiniProgress && ::miniProgress.isInitialized && !buffering) {
            lastMiniProgress = mini
            miniProgress.progress = mini
        }
        // MediaSession position push (0.6.13 audit fix): the
        // service-side position state was written once at load
        // and went stale for the whole track, so the
        // notification / lockscreen position froze. The ticker
        // re-pushes it while playing, throttled to ~8s and under
        // the same ownership guards as every other bridge write.
        val nowMs = SystemClock.elapsedRealtime()
        if (p.isPlaying && nowMs - lastPosPushMs > 8000L) {
            lastPosPushMs = nowMs
            // 0.6.14: the same ~8s throttle banks the reached
            // position for Home's resume rings — local store,
            // no bridge ownership questions, negligible cost
            // (a map write + an off-thread persist).
            current?.let { ListenProgress.record(this, it, p.positionMs, p.durationMs) }
            val t = current
            val prev = PlaybackBridge.state
            if (t != null && prev != null && prev.trackKey == Downloads.key(t) &&
                PlayerRegistry.isOwner(instanceId) && !bridgeMuted
            ) {
                // Same snapshot, fresh position — every other
                // field keeps the value the change-guarded push
                // already established for this track.
                PlaybackBridge.push(
                    prev.copy(
                        positionMs = p.positionMs.takeIf { it >= 0 } ?: prev.positionMs,
                        durationMs = p.durationMs.takeIf { it > 0 } ?: prev.durationMs
                    )
                )
                ArzxshWidget.syncFromState(this, PlaybackBridge.state)
            }
        }
        if (!::nowPlaying.isInitialized || nowPlaying.visibility != View.VISIBLE || seeking) return
        updateSleepLabel()
        // Jank pass: the 500ms ticker touches ONLY the seek bar and
        // the two time labels, and only when their rendered values
        // actually changed — no layout passes, no row re-binding.
        val durInt = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (npSeek.max != durInt) npSeek.max = durInt
        val posInt = pos.toInt()
        if (npSeek.progress != posInt) npSeek.progress = posInt
        val elapsed = fmt(posInt)
        if (elapsed != lastNpElapsed) {
            lastNpElapsed = elapsed
            npElapsed.text = elapsed
        }
        val remaining = "-" + fmt((durInt - posInt).coerceAtLeast(0))
        if (remaining != lastNpRemaining) {
            lastNpRemaining = remaining
            npRemaining.text = remaining
        }
        updateNpLyricLine()
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    /**
     * Favorite state has two generations: the v5 Liked Songs store
     * (full tracks) and the v4.1 `fav_<id>` boolean. A track counts
     * as liked when EITHER says so; toggling writes both, so the
     * heart, the store and old state can never disagree.
     */
    private fun isFavorite(t: Track): Boolean =
        Favorites.contains(this, t) ||
            getPreferences(MODE_PRIVATE).getBoolean("fav_${t.id}", false)

    private fun toggleFavorite() {
        // The Library root shows the Liked count: its retained
        // tree is stale the moment a heart flips.
        retainedRoots.remove("Library")

        val t = current ?: return
        val prefs = getPreferences(MODE_PRIVATE)
        val now = !isFavorite(t)
        if (now) {
            Favorites.add(this, t)
        } else {
            Favorites.remove(this, t)
        }
        prefs.edit().putBoolean("fav_${t.id}", now).apply()
        updateHeart()
    }

    private fun updateHeart() {
        if (!::npHeartBtn.isInitialized) return
        val fav = current?.let { isFavorite(it) } ?: false
        npHeartBtn.setImageResource(
            if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline
        )
        npHeartBtn.setColorFilter(if (fav) accent else white55)
        npHeartBtn.contentDescription = if (fav) "Favorited" else "Favorite"
    }

    // ---------------------------------------------------------------- playback wiring (engine unchanged)

    private fun play(track: Track) {
        // An explicit new play is a fresh intent: any stop/pause
        // recorded against an EARLIER resolution (0.6.3, WS-C)
        // is keyed to that play's token and cannot leak into
        // this one and mute it.
        // 0.6.19: a new play settles a running styled Mix
        // transition first (same rule as a transport tap): the
        // outgoing is released, the EQ override ends, and the
        // player this play retires starts from full volume, so
        // no sweep state can bleed into the next track.
        if (fadeStyle != null) finishCrossfadeNow()
        // 0.6.14: bank the OUTGOING track's reached position
        // before it is replaced — the resume rings on Home read
        // exactly this. Runs before the player is retired, so
        // the position is the one the user actually left at.
        val outTrack = current
        val outPlayer = player
        if (outTrack != null && outPlayer != null &&
            (outTrack.id != track.id || outTrack.source != track.source)
        ) {
            ListenProgress.record(this, outTrack, outPlayer.positionMs, outPlayer.durationMs)
        }
        // A foreground play supersedes any gapless prep for the old
        // track's boundary (manual skip, row tap, error advance):
        // the prepared next is stale the moment this runs.
        discardGaplessPrep()
        discardMixPrep()
        val idx = queue.indexOfFirst { it.id == track.id && it.source == track.source }
        if (idx >= 0) {
            queueIndex = idx
            if (playOrder.isEmpty()) rebuildOrder()
        } else {
            setQueue(listOf(track), 0)
        }
        current = track
        Presence.post(this, "playing", track)
        saveRecent(track)
        // Stats: every play() is a play event (replays included);
        // bank any accumulated listening time first.
        flushListened()
        PlayHistory.record(this, track)
        buffering = true
        updateBufferingUi()
        clearPlaybackError()
        refreshPlaybackUi()
        val token = ++playToken
        maybeSmartTopUp(track)
        maybeGeminiSmartTopUp(track)
        // The outgoing player must never fire completion/error into
        // the NEW track's session (it would advance the queue or
        // print a stale error). Retire it up front (every callback
        // checks the flag); what happens to the instance itself is
        // decided per path below. An outgoing player that is actually
        // audible becomes the crossfade source, so the fade can start
        // from the track the user is hearing even after a background
        // resolution — ladder retries and the Audius fallback
        // re-enter play() and must not lose it.
        player?.let { old ->
            old.retired = true
            if (old.isPlaying) fadeSource = old
        }
        // Local files play from their content URI, offline, always.
        if (track.source == SOURCE_LOCAL) {
            startPlaybackUri(android.net.Uri.parse(track.id))
            return
        }
        // A downloaded copy always wins: instant start, works offline.
        val local = Downloads.localFile(this, track)
        if (local != null) {
            startPlayback(local.absolutePath)
            return
        }
        if (track.source == SOURCE_YOUTUBE) {
            // The direct stream URL is resolved on-device by the
            // retry ladder (see beginYtResolution): the known-good
            // cached resolution first, then the Innertube contexts in
            // last-good-first order, then NewPipe — and a stream the
            // PLAYER rejects advances to the next context instead of
            // killing the track. v5 resolved exactly once and handed
            // the URL to a bare-UA MediaPlayer; one rejection
            // (what=-38) was final. Failures still PRINT every
            // stage's outcome on Now Playing — no generic silence.
            // With crossfade on, the old track keeps playing through
            // the resolution and is faded out when the new one starts
            // — releasing here would make every YouTube transition a
            // hard cut with a silent gap.
            if (crossfadeSec() <= 0) {
                releaseActivePlayer()
                refreshPlaybackUi()
            }
            beginYtResolution(track, token)
        } else {
            // 0.6.13: the id is ONE path segment — encode it as
            // such (an id with / or ? used to corrupt the URL).
            val seg = java.net.URLEncoder.encode(track.id, "UTF-8").replace("+", "%20")
            startPlayback("https://api.audius.co/v1/tracks/$seg/stream?app_name=arzxsh")
        }
    }

    /** Releases the active player (if any) and forgets it as a
     *  crossfade source when it was the source. */
    private fun releaseActivePlayer() {
        val p = player ?: return
        if (fadeSource === p) fadeSource = null
        // A torn-down player has no boundary: drop any gapless prep.
        discardGaplessPrep()
        discardMixPrep()
        p.release()
        player = null
    }

    // ------------------------------------------------------------ YouTube retry ladder (v5.1)

    /**
     * Starts stream resolution for a YouTube track as a staged
     * ladder. Stage order: the session's known-good cached
     * resolution when one exists, then the Innertube contexts in
     * last-good-first order, then NewPipe. Each stage either produces
     * a stream the player accepts, fails resolution (its report is
     * kept), or is REJECTED by the player — which also advances the
     * ladder (see onPlayerFailed). Only when every stage is spent do
     * the Audius fallback and the printed error happen, carrying
     * every stage's outcome. Resolution runs on [playerExecutor],
     * never queued behind a download.
     */
    private fun beginYtResolution(track: Track, token: Int) {
        ytTrack = track
        ytQuality = effectiveQuality()
        ytReports.clear()
        ytCached = StreamResolver.cachedGood(track.id, ytQuality)
        ytStageLabels = if (ytCached?.url != null) {
            listOf("CACHE") + StreamResolver.youtubeStageLabels()
        } else {
            StreamResolver.youtubeStageLabels()
        }
        ytStage = -1
        advanceYtLadder(token)
    }

    private fun advanceYtLadder(token: Int) {
        val track = ytTrack ?: return
        ytStage++
        if (ytStage >= ytStageLabels.size) {
            // Ladder spent: the Audius fallback (standing second
            // source, YouTube Music and Both modes) gets the full
            // report; in Audius-only mode the printed report stands.
            val report = ytReports.joinToString(" · ")
            if (sourceMode() != "audius") {
                tryAudiusFallback(track, report, token)
            } else {
                showPlaybackError("Couldn't play this track — $report")
                refreshPlaybackUi()
                Toast.makeText(this, "This track could not be played.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val label = ytStageLabels[ytStage]
        if (label == "CACHE") {
            val cached = ytCached
            val cachedUrl = cached?.url
            if (cached != null && cachedUrl != null) {
                startPlayback(cachedUrl, cached.userAgent, cached)
            } else {
                advanceYtLadder(token)
            }
            return
        }
        playerExecutor.execute {
            // 0.6.13 audit fix: re-check the token BEFORE the
            // network resolve too — the executor serializes
            // behind earlier stages, and a superseded ladder
            // used to burn a full resolve (up to 30s) before its
            // UI-side check noticed it was stale.
            if (token != playToken) return@execute
            val resolved = StreamResolver.resolveYoutubeStage(track.id, ytQuality, label)
            runOnUiThread {
                if (token != playToken) return@runOnUiThread
                if (resolved.url == null) {
                    ytReports += resolved.report
                    advanceYtLadder(token)
                } else {
                    startPlayback(resolved.url, resolved.userAgent, resolved)
                }
            }
        }
    }

    /** Lowercase alphanumeric form for cross-source song matching. */
    private fun normalizeForMatch(s: String): String {
        var x = s.lowercase()
        x = x.replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
        x = x.replace(
            Regex("\\b(official|video|audio|lyrics|lyric|hd|mv|music|topic|vevo)\\b"),
            " "
        )
        x = x.replace(Regex("[^a-z0-9 ]"), " ")
        return x.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Conservative same-song test for the Audius fallback: only an
     * obvious match qualifies — an exact normalized title, or a
     * strongly containing title, in both cases backed by artist
     * evidence (in the candidate's artist field or its title). A loose
     * match is worse than an honest error, so near-misses lose.
     */
    private fun audiusMatchFor(yt: Track, candidates: List<Track>): Track? {
        val ytTitle = normalizeForMatch(yt.title)
        val ytArtist = normalizeForMatch(yt.artist)
        if (ytTitle.isEmpty()) return null
        var best: Track? = null
        var bestScore = -1
        for (c in candidates) {
            val ct = normalizeForMatch(c.title)
            if (ct.isEmpty()) continue
            val ratio = minOf(ct.length, ytTitle.length).toDouble() /
                maxOf(ct.length, ytTitle.length).coerceAtLeast(1)
            val titleScore = when {
                ct == ytTitle -> 3
                (ct.contains(ytTitle) || ytTitle.contains(ct)) && ratio >= 0.7 -> 2
                else -> 0
            }
            if (titleScore == 0) continue
            val ca = normalizeForMatch(c.artist)
            val artistHit = ytArtist.isNotEmpty() &&
                ((ca.isNotEmpty() && (ca.contains(ytArtist) || ytArtist.contains(ca))) ||
                    ct.contains(ytArtist))
            val plausible = artistHit || (titleScore == 3 && ytArtist.isEmpty())
            if (!plausible) continue
            val score = titleScore * 10 + if (artistHit) 5 else 0
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    /**
     * When a YouTube track fails BOTH stream resolvers, search Audius
     * for the same song; on a plausible match, swap it into the queue
     * slot and play it, telling the user plainly. No match → the
     * printed resolver report stands as the diagnosis.
     */
    private fun tryAudiusFallback(ytTrack: Track, report: String, token: Int) {
        playerExecutor.execute {
            var match: Track? = null
            try {
                val q = URLEncoder.encode(
                    listOf(ytTrack.title, ytTrack.artist).filter { it.isNotBlank() }.joinToString(" "),
                    "UTF-8"
                )
                val candidates = fetch("/tracks/search?query=$q&limit=10") ?: emptyList()
                match = audiusMatchFor(ytTrack, candidates)
            } catch (_: Throwable) {
                match = null
            }
            val found = match
            runOnUiThread {
                if (token != playToken) return@runOnUiThread
                if (found == null) {
                    showPlaybackError("Couldn't play this track — $report")
                    refreshPlaybackUi()
                    Toast.makeText(this@MainActivity, "This track could not be played.", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val idx = queue.indexOfFirst { it.id == ytTrack.id && it.source == ytTrack.source }
                if (idx >= 0) {
                    val q2 = queue.toMutableList()
                    q2[idx] = found
                    queue = q2
                }
                pendingNpNotice = "That version failed — playing another version instead."
                Toast.makeText(
                    this@MainActivity,
                    "That version failed — playing another version instead.",
                    Toast.LENGTH_LONG
                ).show()
                // The fallback is the SAME play continuing, not a
                // new intent: a stop/pause recorded against it
                // transfers to the fallback's token, and the start
                // it just built lands paused like any other start
                // of this play.
                val intentHeld = suppressPlayToken == token
                play(found)
                if (intentHeld) {
                    suppressPlayToken = playToken
                    player?.pause()
                    refreshPlaybackUi()
                }
            }
        }
    }

    /** Shows a playback failure on Now Playing and keeps it
     *  there. 0.6.13: the caller-composed diagnostic (source,
     *  ladder report, exception text) goes to the LOG ONLY —
     *  the screen gets one plain line, never internals. */
    private fun showPlaybackError(text: String) {
        android.util.Log.e("Playback", text)
        if (!::npError.isInitialized) return
        // Any printed outcome is terminal for the current resolve:
        // the buffering indicators stand down.
        if (buffering) {
            buffering = false
            updateBufferingUi()
        }
        npError.text = "Couldn't play this track. Try another one."
        npError.visibility = View.VISIBLE
    }

    private fun clearPlaybackError() {
        if (!::npError.isInitialized) return
        npError.text = ""
        npError.visibility = View.GONE
    }

    /** Crossfade length from Settings, in seconds (0 = off, the
     *  default — with 0 every transition behaves exactly as v4.1). */
    private fun crossfadeSec(): Int =
        getPreferences(MODE_PRIVATE).getInt("crossfade_seconds", 0).coerceIn(0, 12)

    /** Shared player setup for every source: [stream] is a direct
     *  audio URL or a downloaded file's path. [userAgent] is the UA of
     *  the client context that produced a YouTube URL (googlevideo
     *  binds URLs to it); [resolved] marks a YouTube ladder start,
     *  whose player errors advance the ladder instead of failing the
     *  track outright. */
    private fun startPlayback(
        stream: String,
        userAgent: String? = null,
        resolved: StreamResolver.Resolved? = null
    ) = startPlaybackInternal(stream, null, userAgent, resolved)

    /** Player setup for a content:// data source (local files). */
    private fun startPlaybackUri(uri: android.net.Uri) =
        startPlaybackInternal(null, uri, null, null)

    /**
     * Builds one ExoPlayer for the new stream and makes it [player].
     * Its HTTP data source sends [userAgent] — the actual v5.1
     * playback fix. v5's MediaPlayer could not set a UA at all, so
     * googlevideo saw Stagefright's default and rejected the
     * resolved URL (what=-38) even though resolution had succeeded.
     *
     * Crossfade keeps v5's semantics on the new engine: when
     * crossfade is on, the new track is a DIFFERENT track, and the
     * previous track is still audible ([fadeSource]), the new player
     * starts silent and [crossfadeTick] swaps the volumes over the
     * configured seconds; any failure falls back to the hard cut.
     * Repeat-one restarts never fade into themselves.
     */
    private fun startPlaybackInternal(
        stream: String?,
        uri: android.net.Uri?,
        userAgent: String?,
        resolved: StreamResolver.Resolved?
    ) {
        // 0.6.3 (WS-D Bug A): a resolution that outlived its
        // activity instance must never build a player here. This
        // was the zombie mint: teardown released the old player,
        // then the late completion ran in the DEAD instance,
        // built a fresh ExoPlayer and pressed play — audio with
        // no live UI owning it and no notification controlling
        // it (the service had already been stopped).
        if (!PlayerRegistry.isOwner(instanceId)) return
        bridgeMuted = false
        val old = player
        val forTrack = current
        val sessionToken = playToken
        val fade = fadeSource
        val sameTrack = forTrack != null && activePlayerTrack != null &&
            forTrack.id == activePlayerTrack?.id && forTrack.source == activePlayerTrack?.source
        // 0.6.19: a custom Mix transition for the pair
        // (outgoing → this track) overrides the global crossfade
        // for this start — its length, and its style (consumed
        // by onPlayerReady). Repeat-one restarts never count
        // (sameTrack), and the sleep fade keeps sole ownership
        // of volume while it runs.
        val prevTrack = activePlayerTrack
        val mixT = if (!sameTrack && forTrack != null && prevTrack != null) {
            mixTransitionFor(prevTrack, forTrack)
        } else null
        val fadeMs = if (mixT != null) mixT.lengthSec * 1000 else crossfadeSec() * 1000
        pendingFadeStyle = if (mixT != null && !sleepFadeRunning) mixT.style else null
        val canFade = fadeMs > 0 && fade != null && !sameTrack && fade.isPlaying && !sleepFadeRunning
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent ?: "arzxsh (Android)")
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setAllowCrossProtocolRedirects(false)
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory))
            )
            .build()
        val holder = EnginePlayer(exo)
        player = holder
        // 0.6.3: this player belongs to the process registry —
        // a future instance's claim or this instance's teardown
        // releases it even if every other path forgets it.
        PlayerRegistry.register(instanceId) { holder.release() }
        activePlayerTrack = forTrack
        // 0.6.8: a track starting inside the sleep fade window
        // starts ON the ramp, not at unity — the fade survives
        // the player swap (the tick keeps re-deriving it too).
        if (sleepFadeRunning) holder.setVolume(sleepFadeVolumeNow())
        // 0.6.1 (background playback): keep the network/CPU path
        // awake while streaming, so a screen-off phone does not
        // stall mid-song; the foreground service keeps the process.
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        // Every new player = a track starting: the media
        // notification/session service runs from here, and the
        // notification permission is asked at this first play.
        PlaybackService.start(this)
        requestNotifPermissionIfNeeded()
        exo.setAudioAttributes(
            Media3AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build(),
            // 0.6.13 audit fix: handleAudioFocus TRUE — the
            // app shipped with focus handling OFF, so other
            // apps' audio (calls aside, which the telephony
            // layer handles) talked straight over playback and
            // arzxsh never ducked or paused for anyone.
            true
        )
        val item = when {
            uri != null -> MediaItem.fromUri(uri)
            stream != null && stream.startsWith("/") ->
                MediaItem.fromUri(android.net.Uri.fromFile(java.io.File(stream)))
            stream != null -> MediaItem.fromUri(stream)
            else -> null
        }
        if (item == null) {
            showPlaybackError("Player error: no stream to play")
            refreshPlaybackUi()
            return
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (holder.retired || player !== holder) return
                when (state) {
                    Player.STATE_BUFFERING -> {
                        buffering = true
                        updateBufferingUi()
                    }
                    Player.STATE_READY -> if (!holder.readyFired) {
                        holder.readyFired = true
                        onPlayerReady(holder, old, forTrack, canFade, fadeMs, resolved)
                    }
                    Player.STATE_ENDED -> handleCompletion()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (holder.retired || player !== holder) return
                onPlayerFailed(holder, forTrack, resolved, sessionToken, error)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (holder.retired || player !== holder) return
                // ExoPlayer starts asynchronously (MediaPlayer's
                // start() looked instant), so the transport icons
                // follow the REAL playing state from here.
                refreshPlaybackUi()
            }
        }
        holder.listener = listener
        exo.addListener(listener)
        // A styled Mix entrance also starts silent (0.6.19): if
        // the styled run turns out not to start (a paused
        // landing), onPlayerReady's not-faded path restores the
        // volume, so the track can never sit silent.
        if (canFade || pendingFadeStyle != null) holder.setVolume(0f)
        try {
            exo.setMediaItem(item)
            exo.prepare()
            if (suppressPlayToken == sessionToken) {
                // Stopped or paused mid-resolution (0.6.3, WS-C):
                // the start lands PREPARED AND SILENT — the
                // user's stop is never overridden by a late READY,
                // on this build or any retry the same play makes.
            } else {
                exo.play()
            }
        } catch (e: Exception) {
            showPlaybackError("Player error: ${shortErr(e)}")
            refreshPlaybackUi()
        }
    }

    /** The new player reached READY: the v5 "prepared" moment. A
     *  YouTube stream that actually starts is remembered as
     *  known-good (replays skip resolution); the crossfade partner is
     *  consumed exactly once — faded out, or released for the hard
     *  cut — and any other superseded player is released. */
    private fun onPlayerReady(
        holder: EnginePlayer,
        old: EnginePlayer?,
        forTrack: Track?,
        canFade: Boolean,
        fadeMs: Int,
        resolved: StreamResolver.Resolved?
    ) {
        buffering = false
        updateBufferingUi()
        if (resolved != null && forTrack != null) {
            StreamResolver.rememberGood(forTrack.id, ytQuality, resolved)
        }
        val notice = pendingNpNotice
        if (notice != null) {
            pendingNpNotice = null
            showPlaybackError(notice)
        } else {
            clearPlaybackError()
        }
        val partner = fadeSource
        fadeSource = null
        if (old != null && old !== holder && old !== partner) {
            old.release()
        }
        var faded = false
        // 0.6.19: a custom Mix pair takes this start over. With
        // an audible partner it is a real styled crossfade; with
        // none (the outgoing already ended — the overlap window
        // was missed) the style shapes a solo fade-in instead of
        // a hard cut. Either way the global path below is skipped.
        val style = pendingFadeStyle
        pendingFadeStyle = null
        if (style != null && canFade && partner != null && partner !== holder) {
            try {
                if (style == MixStyle.RISE) eqController.sync(holder.audioSessionId)
                beginStyledTransition(partner, fadeMs, style)
                faded = true
            } catch (_: Exception) {
                faded = false
            }
        } else if (style != null && partner == null &&
            (holder.isPlaying || holder.playWhenReady) && !sleepFadeRunning
        ) {
            try {
                if (style == MixStyle.RISE) eqController.sync(holder.audioSessionId)
                holder.setVolume(0f)
                beginStyledTransition(null, fadeMs, style)
                faded = true
            } catch (_: Exception) {
                faded = false
            }
        }
        if (!faded && style == null && canFade && partner != null && partner !== holder) {
            try {
                beginCrossfade(partner, fadeMs)
                faded = true
            } catch (_: Exception) {
                faded = false
            }
        }
        if (!faded) {
            if (partner != null && partner !== holder) partner.release()
            // Unity — unless the sleep fade owns the volume
            // right now (0.6.8), in which case the new player
            // lands on the ramp instead of punching through it.
            holder.setVolume(if (sleepFadeRunning) sleepFadeVolumeNow() else 1f)
        }
        refreshPlaybackUi()
    }

    /**
     * The player rejected (or lost) its stream. For a YouTube ladder
     * start this is NOT the end: the attempt's outcome joins the
     * report, the session cache entry is evicted, and the ladder
     * advances to the next client context — the fix for v5's "one
     * resolution, one rejection, dead track". Any other source
     * prints the failure on Now Playing exactly like v5 did, now
     * with ExoPlayer's error code name instead of MediaPlayer codes.
     */
    private fun onPlayerFailed(
        holder: EnginePlayer,
        forTrack: Track?,
        resolved: StreamResolver.Resolved?,
        sessionToken: Int,
        error: PlaybackException
    ) {
        // Buffering is NOT cleared here: a ladder rejection retries
        // with another client (still resolving); terminal failures
        // clear it via showPlaybackError.
        if (player === holder) player = null
        pendingFadeStyle = null
        holder.release()
        if (resolved != null && forTrack != null && sessionToken == playToken &&
            ytTrack?.id == forTrack.id && ytTrack?.source == forTrack.source
        ) {
            ytReports += "${resolved.clientLabel ?: "stream"}: player rejected (${error.errorCodeName})"
            StreamResolver.forgetGood(forTrack.id, ytQuality)
            advanceYtLadder(sessionToken)
            return
        }
        val src = when (forTrack?.source) {
            SOURCE_YOUTUBE -> "YouTube stream"
            SOURCE_AUDIUS -> "Audius stream"
            SOURCE_LOCAL -> "local file"
            else -> "stream"
        }
        showPlaybackError(
            "Player error playing $src (${error.errorCodeName}). The resolved URL was rejected."
        )
        refreshPlaybackUi()
        Toast.makeText(this, "This track could not be played.", Toast.LENGTH_SHORT).show()
    }

    private fun beginCrossfade(old: EnginePlayer, fadeMs: Int) {
        // Retire any previous outgoing player first.
        outPlayer?.let { prev ->
            if (prev !== old) prev.release()
        }
        handler.removeCallbacks(crossfadeTick)
        outPlayer = old
        fadeStep = 0
        fadeTotalSteps = (fadeMs / 100).coerceAtLeast(1)
        handler.postDelayed(crossfadeTick, 100)
        // The visualizer follows `player` (its position drives the
        // bars), which already points at the INCOMING player.
    }

    /**
     * Starts a styled Mix transition (0.6.19): [out] is the
     * outgoing deck (null on the solo fade-in path), the incoming
     * deck is [player], already playing at volume 0. The shared
     * [crossfadeTick] drives the curve; [finishCrossfadeNow] is
     * the single teardown every end/interruption path funnels
     * through, exactly like the legacy fade.
     *
     * RISE LIMITATION, stated plainly: the EQ sweep rides ONE
     * [android.media.audiofx.Equalizer] on the INCOMING player's
     * audio session through [EqController]'s override — the app
     * has no per-deck filter/DSP chain in its playback path, so
     * this is an automated band-gain sweep (lows stay, highs open
     * up), not a true resonant low-pass filter sweep. It sounds
     * like a filter opening because the top three bands travel
     * ~15 dB across the window; it is not one, and the report
     * says so.
     */
    private fun beginStyledTransition(out: EnginePlayer?, fadeMs: Int, style: MixStyle) {
        outPlayer?.let { prev ->
            if (prev !== out) prev.release()
        }
        handler.removeCallbacks(crossfadeTick)
        outPlayer = out
        fadeStep = 0
        fadeTotalSteps = (fadeMs / 100).coerceAtLeast(1)
        fadeStyle = style
        if (style == MixStyle.RISE && ::eqController.isInitialized) {
            // The override lands on whichever session the
            // controller is attached to — the incoming player's,
            // synced by the caller before this runs.
            eqController.beginOverride()
            player?.let { applyStyledCurve(style, 0f, out, it) }
        }
        handler.postDelayed(crossfadeTick, 100)
    }

    /** Ends a running crossfade immediately: outgoing player
     *  released, active player restored to full volume. For a
     *  styled Mix transition it also ends the EQ override, so the
     *  user's own EQ is what the incoming player keeps — a Rise
     *  sweep can never leak past its transition. */
    private fun finishCrossfadeNow() {
        handler.removeCallbacks(crossfadeTick)
        outPlayer?.release()
        outPlayer = null
        if (fadeStyle != null) {
            fadeStyle = null
            if (::eqController.isInitialized) eqController.endOverride()
        }
        player?.setVolume(1f)
    }

    // ------------------------------------------------- v6.1: gapless playback

    /** 0.6.20 diagnostics: the most recent transition outcome as
     *  ONE plain string in prefs ("gapless fired", "mix fired",
     *  "fallback: prep resolve failed", "fallback: prep stream
     *  rejected", plus the incoming track's title), surfaced in
     *  Settings under the Gapless row so a phone test can prove
     *  which path a boundary took. Plain words and stage labels
     *  only — never exception text, never a stream URL. */
    private fun recordTransition(outcome: String, track: Track?) {
        val title = track?.title?.takeIf { it.isNotBlank() }
        val text = if (title != null) "$outcome — $title" else outcome
        try {
            getPreferences(MODE_PRIVATE).edit()
                .putString("last_transition", text).apply()
        } catch (_: Exception) {
        }
    }

    private fun gaplessOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Gapless playback", true)

    /**
     * The definite next queue index per the play ORDER (shuffle
     * order, not raw queue order) — the same computation
     * handleCompletion advances by. Null when there is no definite
     * next: repeat-one, end of queue without repeat-all, or the
     * repeat-all wrap would land on the current track itself.
     */
    private fun expectedNextIndex(): Int? {
        if (repeatMode == 2) return null
        if (queue.isEmpty() || queueIndex !in queue.indices || playOrder.isEmpty()) return null
        val pos = currentOrderPos()
        if (pos < 0) return null
        return if (pos + 1 < playOrder.size) {
            playOrder[pos + 1]
        } else if (repeatMode == 1) {
            val first = playOrder[0]
            if (first == queueIndex) null else first
        } else {
            null
        }
    }

    /** Pair key ("<next>><afterNext>") whose after-next warm
     *  resolve already ran; one warm per pair, re-armed when the
     *  pair changes. */
    private var afterNextWarmedFor: String? = null

    /**
     * Warms the track AFTER next (0.6.1 refinement, Arz: "the next
     * one queue is already cached"): a bare stream resolution —
     * no player, no buffering — whose only product is a warm entry
     * in the resolver's session cache, so a double-skip or the
     * following transition starts at the ladder's CACHE stage
     * instead of a cold context walk. Exactly one level deep:
     * queue-wide caching would burn data and battery on
     * skip-heavy listening. The prepared NEXT player (which does
     * buffer its head via prepare()) is [prepareGapless]'s job.
     */
    private fun maybeWarmAfterNext() {
        if (!gaplessOn() || crossfadeSec() > 0) return
        if (current == null) return
        val nextIdx = expectedNextIndex() ?: return
        val pos = currentOrderPos()
        if (pos < 0 || playOrder.isEmpty()) return
        val size = playOrder.size
        val nextPos = if (pos + 1 < size) pos + 1 else 0
        var afterPos = nextPos + 1
        if (afterPos >= size) {
            if (repeatMode != 1) return
            afterPos = 0
        }
        val afterIdx = playOrder[afterPos]
        if (afterIdx == queueIndex || afterIdx == nextIdx) return
        val after = queue.getOrNull(afterIdx) ?: return
        // Only YouTube tracks resolve at all; a downloaded copy
        // plays instantly and needs no warm cache.
        if (after.source != SOURCE_YOUTUBE) return
        if (Downloads.localFile(this, after) != null) return
        val next = queue.getOrNull(nextIdx) ?: return
        val pairKey = Downloads.key(next) + ">" + Downloads.key(after)
        if (afterNextWarmedFor == pairKey) return
        afterNextWarmedFor = pairKey
        val quality = effectiveQuality()
        gaplessExecutor.execute {
            val resolved = try {
                StreamResolver.resolveYoutube(after.id, quality)
            } catch (e: Exception) {
                null
            }
            if (resolved?.url != null) {
                StreamResolver.rememberGood(after.id, quality, resolved)
            }
        }
    }

    /** Drops any prepared/armed next track. The prepared player is
     *  released (unless it already activated — activation clears
     *  [gaplessPrep] first, so this never kills the live player). */
    private fun discardGaplessPrep() {
        gaplessFire?.let { handler.removeCallbacks(it) }
        gaplessFire = null
        gaplessArmingFor = null
        val prep = gaplessPrep
        gaplessPrep = null
        if (prep != null && !prep.activated) prep.holder.release()
    }

    /**
     * Runs on the 500ms ticker. With ~30s left on a definite next
     * track (crossfade off, gapless on, no sleep-after-track; 45s
     * for a streamed next track since 0.6.20), the next stream is
     * pre-resolved on the player executor (YouTube: the session
     * cache first, then the same ladder stages foreground
     * playback walks) and a second player is built and PREPARED —
     * ExoPlayer
     * buffers the stream's head, not merely resolves its URL: a
     * resolved-but-unprepared stream could still stall the seam.
     * When the
     * boundary comes within ~1.5s and the prep is READY, a one-shot
     * timer is armed for the exact remaining time.
     *
     * HONEST LIMIT: the swap is scheduled from the player's own
     * duration/position and fires on the main-thread handler, so
     * the seam lands within a handler tick of the true boundary
     * (typically single-digit ms, worst case a frame or two) — it
     * is NOT sample-accurate. If the prep is not ready in time, or
     * anything changed underneath, the normal end-of-track path
     * runs instead: the transition is never worse than today's cut.
     */
    private fun maybeArmGapless() {
        // 0.6.19: a custom Mix transition for the current pair
        // owns this boundary outright — the gapless swap (a hard
        // cut at the end) must never pre-empt the overlap. The
        // Mix scheduler's own fallback covers a failed prep.
        if (currentMixPair() != null) {
            if (gaplessPrep != null || gaplessArmingFor != null) discardGaplessPrep()
            return
        }
        if (!gaplessOn() || crossfadeSec() > 0 || sleepAfterTrack || sleepFadeRunning) {
            if (gaplessPrep != null || gaplessArmingFor != null) discardGaplessPrep()
            return
        }
        val p = player ?: return
        if (current == null || !p.isPlaying) return
        val dur = p.durationMs
        if (dur <= 0) return
        val remaining = dur - p.positionMs
        val nextIdx = expectedNextIndex()
        if (nextIdx == null) {
            if (gaplessPrep != null || gaplessArmingFor != null) discardGaplessPrep()
            return
        }
        val next = queue.getOrNull(nextIdx) ?: return
        val nextKey = Downloads.key(next)
        val prep = gaplessPrep
        if (prep != null) {
            if (Downloads.key(prep.track) == nextKey) {
                scheduleGaplessFire(remaining)
                return
            }
            discardGaplessPrep()
        }
        if (gaplessArmingFor == nextKey) return // resolution in flight
        val localFile = Downloads.localFile(this, next)
        // Arm window: ~30s out normally; for SHORT tracks (under
        // ~90s total) arming starts at track start — waiting for
        // the last 30s of a 60-second song would leave the
        // resolution + prepare no runway at all. 0.6.20: a
        // STREAMED next track (YouTube, nothing on disk) arms at
        // 45s — its ladder resolution + prepare needs the extra
        // runway, and a late prep is a silent fallback.
        val streamedNext = localFile == null && next.source == SOURCE_YOUTUBE
        val armWindow = when {
            dur <= 90_000 -> Long.MAX_VALUE
            streamedNext -> 45_000L
            else -> 32_000L
        }
        if (remaining > armWindow) return
        gaplessArmingFor = nextKey
        when {
            next.source == SOURCE_LOCAL ->
                // Local tracks ARE their content URI (same source
                // startPlaybackUri plays); MediaItem parses it.
                prepareGapless(next, next.id, null)
            localFile != null ->
                prepareGapless(next, localFile.absolutePath, null)
            next.source == SOURCE_YOUTUBE -> {
                val quality = effectiveQuality()
                // 0.6.20: the session's known-good cache first —
                // the exact stream foreground playback succeeded
                // with, zero network. Foreground checks it in
                // beginYtResolution; the prep used to skip it and
                // pay a full one-shot resolve every boundary.
                val cached = StreamResolver.cachedGood(next.id, quality)
                val cachedUrl = cached?.url
                if (cached != null && cachedUrl != null) {
                    prepareGapless(
                        next, cachedUrl, cached, quality,
                        StreamResolver.youtubeStageLabels(), fromCache = true
                    )
                } else {
                    // No cache: walk the SAME ladder foreground
                    // playback walks, first stage with a URL wins.
                    // The stages after it ride along in the prep —
                    // if the player rejects this stream, the prep
                    // advances instead of dying (see
                    // advanceGaplessPrep).
                    val labels = StreamResolver.youtubeStageLabels()
                    gaplessExecutor.execute {
                        var found: StreamResolver.Resolved? = null
                        var foundIdx = -1
                        for ((i, label) in labels.withIndex()) {
                            val r = try {
                                StreamResolver.resolveYoutubeStage(next.id, quality, label)
                            } catch (e: Exception) {
                                null
                            }
                            if (r?.url != null) {
                                found = r
                                foundIdx = i
                                break
                            }
                        }
                        runOnUiThread {
                            // Superseded while resolving (skip,
                            // queue change, toggle off): drop it.
                            if (gaplessArmingFor != nextKey) return@runOnUiThread
                            val r = found
                            val url = r?.url
                            if (r == null || url == null) {
                                // No stage resolved: the boundary
                                // uses the normal foreground
                                // ladder — never worse than before.
                                recordTransition("fallback: prep resolve failed", next)
                                gaplessArmingFor = null
                                return@runOnUiThread
                            }
                            prepareGapless(
                                next, url, r, quality,
                                labels.drop(foundIdx + 1)
                            )
                        }
                    }
                }
            }
            else -> // Audius: the canonical stream endpoint, the
                // same URL play() starts for an Audius track (id
                // encoded as one path segment, 0.6.13).
                prepareGapless(
                    next,
                    "https://api.audius.co/v1/tracks/" +
                        java.net.URLEncoder.encode(next.id, "UTF-8").replace("+", "%20") +
                        "/stream?app_name=arzxsh",
                    null
                )
        }
    }

    /** Builds the second player for [next] and prepares it paused.
     *  Its listener only marks readiness until activation; after
     *  activation it behaves like a normal player listener.
     *  [quality] / [pendingStages] / [fromCache] carry the prep's
     *  ladder state for a YouTube stream (see [GaplessPrep]). */
    private fun prepareGapless(
        next: Track,
        uriString: String,
        resolved: StreamResolver.Resolved?,
        quality: String? = null,
        pendingStages: List<String> = emptyList(),
        fromCache: Boolean = false
    ) {
        // 0.6.3 (WS-D): a dead instance arms nothing — an armed
        // prep in a ghost instance is a player waiting to fire.
        if (!PlayerRegistry.isOwner(instanceId)) return
        // Construction mirrors startPlaybackInternal EXACTLY (the
        // matched-UA HTTP factory is the v5.1 playback fix; a prep
        // built any other way would be rejected by googlevideo):
        // same factory, same audio attributes, plus the wake mode
        // a backgrounded player needs.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(resolved?.userAgent ?: "arzxsh (Android)")
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setAllowCrossProtocolRedirects(false)
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory))
            )
            .build()
        exo.setAudioAttributes(
            Media3AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build(),
            // 0.6.13 audit fix: handleAudioFocus TRUE — the
            // app shipped with focus handling OFF, so other
            // apps' audio (calls aside, which the telephony
            // layer handles) talked straight over playback and
            // arzxsh never ducked or paused for anyone.
            true
        )
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        val holder = EnginePlayer(exo)
        // 0.6.3: registered like every player — a claim or
        // teardown releases an armed prep instead of leaving a
        // prepared player behind in a dead instance.
        PlayerRegistry.register(instanceId) { holder.release() }
        val prep = GaplessPrep(next, holder, resolved, quality, pendingStages, fromCache)
        // Defensive (0.6.20): never overwrite a live prep without
        // releasing it — every legitimate caller reaches here
        // with gaplessPrep already null (activation and discard
        // both clear it first), so a non-null value here is a
        // superseded resolve that landed after a re-arm for the
        // same track; orphaning its prepared player until
        // teardown would leak the stream it is buffering.
        val staleGapless = gaplessPrep
        if (staleGapless != null) staleGapless.holder.release()
        gaplessPrep = prep
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (holder.retired) return
                if (!prep.activated) {
                    if (state == Player.STATE_READY) prep.ready = true
                    return
                }
                if (holder !== player) return
                if (state == Player.STATE_ENDED) handleCompletion()
                else if (state == Player.STATE_READY) buffering = false
                refreshPlaybackUi()
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                if (holder.retired) return
                if (prep.activated && holder === player) refreshPlaybackUi()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (holder.retired) return
                if (!prep.activated) {
                    // 0.6.20: a rejected prep stream ADVANCES the
                    // ladder and re-prepares (bounded by the stage
                    // list) instead of dying on first refusal.
                    // Still silent — the boundary just takes the
                    // normal path if every stage is spent.
                    if (gaplessPrep === prep) advanceGaplessPrep(prep)
                } else if (holder === player) {
                    onPlayerFailed(holder, next, resolved, playToken, error)
                }
            }
        }
        holder.listener = listener
        exo.addListener(listener)
        try {
            val item = if (uriString.startsWith("/")) {
                MediaItem.fromUri(android.net.Uri.fromFile(java.io.File(uriString)))
            } else {
                MediaItem.fromUri(uriString)
            }
            exo.setMediaItem(item)
            // playWhenReady stays false: prepared and buffered, but
            // silent until the boundary activation calls play().
            exo.prepare()
        } catch (e: Exception) {
            if (gaplessPrep === prep) discardGaplessPrep()
        }
    }

    /** 0.6.20: a gapless prep whose stream the player REJECTED
     *  before activation walks its remaining ladder stages and
     *  re-prepares with the next stage's URL/UA — the same
     *  advance-on-rejection the foreground ladder has had since
     *  v5.1. Bounded by the stage list: each re-prepare consumes
     *  at least one stage. A cache-sourced rejection evicts the
     *  cache entry, mirroring [onPlayerFailed]. The arming key is
     *  KEPT while stages walk, so the ticker cannot start a
     *  competing resolve; it is released only when a stage lands
     *  (the new prep owns the boundary) or every stage is spent.
     *  Silent throughout — worst case is today's fallback. */
    private fun advanceGaplessPrep(prep: GaplessPrep) {
        val next = prep.track
        val nextKey = Downloads.key(next)
        val quality = prep.quality
        val stages = prep.pendingStages
        if (prep.fromCache && quality != null) {
            StreamResolver.forgetGood(next.id, quality)
        }
        // Detach the dead prep (its holder's release retires it,
        // so no late callback can touch the successor) but keep
        // gaplessArmingFor: the stage walk below owns it now. A
        // boundary timer armed for THIS prep dies with it — the
        // ticker re-arms for the successor if time remains.
        gaplessFire?.let { handler.removeCallbacks(it) }
        gaplessFire = null
        if (gaplessPrep === prep) gaplessPrep = null
        prep.holder.release()
        if (quality == null || stages.isEmpty()) {
            recordTransition("fallback: prep stream rejected", next)
            if (gaplessArmingFor == nextKey) gaplessArmingFor = null
            return
        }
        gaplessExecutor.execute {
            var found: StreamResolver.Resolved? = null
            var foundIdx = -1
            for ((i, label) in stages.withIndex()) {
                val r = try {
                    StreamResolver.resolveYoutubeStage(next.id, quality, label)
                } catch (e: Exception) {
                    null
                }
                if (r?.url != null) {
                    found = r
                    foundIdx = i
                    break
                }
            }
            runOnUiThread {
                // Superseded while walking (skip, queue change,
                // toggle off — each clears or replaces the arming
                // key): drop the result and touch nothing.
                if (gaplessArmingFor != nextKey) return@runOnUiThread
                val r = found
                val url = r?.url
                if (r == null || url == null) {
                    recordTransition("fallback: prep stream rejected", next)
                    gaplessArmingFor = null
                    return@runOnUiThread
                }
                prepareGapless(next, url, r, quality, stages.drop(foundIdx + 1))
            }
        }
    }

    /** Arms the one-shot boundary timer once the prep is READY and
     *  the end is ~1.5s out. */
    private fun scheduleGaplessFire(remainingMs: Long) {
        val prep = gaplessPrep ?: return
        if (!prep.ready || prep.activated || gaplessFire != null) return
        if (remainingMs > 1600) return
        val fire = Runnable { fireGapless() }
        gaplessFire = fire
        handler.postDelayed(fire, remainingMs.coerceAtLeast(0))
    }

    /** Boundary moment: revalidate EVERYTHING (order, toggles,
     *  sleep state, still playing) before swapping. Any mismatch
     *  discards the prep and the normal completion path — which
     *  fires from the old player's own STATE_ENDED — handles it. */
    private fun fireGapless() {
        gaplessFire = null
        val prep = gaplessPrep ?: return
        val p = player
        if (!gaplessOn() || crossfadeSec() > 0 || sleepAfterTrack || sleepAfterQueue ||
            sleepFadeRunning ||
            p == null || !p.isPlaying || !prep.ready
        ) {
            discardGaplessPrep()
            return
        }
        val nextIdx = expectedNextIndex()
        val next = nextIdx?.let { queue.getOrNull(it) }
        if (nextIdx == null || next == null || Downloads.key(next) != Downloads.key(prep.track)) {
            discardGaplessPrep()
            return
        }
        activateGapless(prep, nextIdx)
    }

    /** Hands a prep's ladder state to the foreground ladder at
     *  activation: [beginYtResolution] establishes ytStage /
     *  ytStageLabels / ytReports for a foreground play, and an
     *  activated prep must establish the same state for ITS
     *  track — the stage that produced the prep's stream counts
     *  as consumed, the prep's untried stages remain. Without
     *  the handover, a rejection of the activated player walked
     *  the PREVIOUS track's ladder position: mid-list it skipped
     *  this track's early stages, at the last stage it fell
     *  straight through to the Audius fallback or the error with
     *  none of this track's own contexts tried. */
    private fun adoptPrepLadder(
        resolved: StreamResolver.Resolved?,
        pendingStages: List<String>,
        fromCache: Boolean
    ) {
        if (resolved == null) return
        ytReports.clear()
        ytCached = if (fromCache) resolved else null
        ytStageLabels = if (fromCache) {
            listOf("CACHE") + StreamResolver.youtubeStageLabels()
        } else {
            StreamResolver.youtubeStageLabels()
        }
        ytStage = ytStageLabels.size - pendingStages.size - 1
    }

    /** The swap itself: play()'s bookkeeping, but the new player
     *  is already prepared, so starting it IS the boundary — the
     *  old player is released only after the prep is installed,
     *  and its retired/listener guards keep its late STATE_ENDED
     *  from double-advancing the queue. */
    private fun activateGapless(prep: GaplessPrep, nextIdx: Int) {
        val next = prep.track
        recordTransition("gapless fired", next)
        flushListened()
        saveRecent(next)
        com.arzx.music.PlayHistory.record(this, next)
        // 0.6.13 audit fix: the ladder state follows the track —
        // beginYtResolution sets ytTrack/ytQuality for
        // foreground plays, but a gapless activation never did,
        // so when the ACTIVATED player errored, onPlayerFailed
        // saw a stale ytTrack (the previous song): it evicted
        // the wrong cache entry and the Audius fallback matched
        // the wrong title, or skipped entirely.
        ytTrack = next
        ytQuality = effectiveQuality()
        adoptPrepLadder(prep.resolved, prep.pendingStages, prep.fromCache)
        playToken++
        queueIndex = nextIdx
        prep.activated = true
        gaplessPrep = null
        gaplessArmingFor = null
        // A prep whose stream actually starts is known-good, same
        // as a foreground ladder success (onPlayerReady's rule).
        if (prep.resolved != null) {
            StreamResolver.rememberGood(next.id, effectiveQuality(), prep.resolved)
        }
        val old = player
        current = next
        player = prep.holder
        activePlayerTrack = next
        buffering = false
        if (old != null && old !== prep.holder) {
            if (fadeSource === old) fadeSource = null
            old.release()
        }
        prep.holder.play()
        // Per-track surfaces: refreshPlaybackUi's track-change
        // branch refetches NP lyrics + ambient for the new track
        // (the same funnel a foreground play uses); an open lyrics
        // overlay is re-opened on the new track.
        npLyrics = null
        npLyricsKey = null
        if (::lyricsOverlay.isInitialized && lyricsOverlay.visibility == View.VISIBLE) {
            hideLyrics()
            showLyrics()
        }
        npLyricIdx = -2
        lastNpLyricText = null
        refreshPlaybackUi()
    }

    // ------------------------------------------------- 0.6.19: Mix playback

    /** The custom transition stored for (out → in) in the
     *  playlist the current playback claims, or null (Auto).
     *  Also consulted by [startPlaybackInternal] for starts the
     *  scheduler did not fire (manual skips, missed windows). */
    private fun mixTransitionFor(out: Track, incoming: Track): MixTransition? {
        val pid = mixPlaylistId ?: return null
        return MixStore.get(this, pid, out, incoming)
    }

    /** The (transition, next track, next queue index) governing
     *  the boundary the CURRENT track is approaching, or null
     *  when that boundary is Auto / has no definite next. Pure
     *  state reads — the ticker and the gapless guard call it. */
    private fun currentMixPair(): Triple<MixTransition, Track, Int>? {
        val pid = mixPlaylistId ?: return null
        val cur = current ?: return null
        val nextIdx = expectedNextIndex() ?: return null
        val next = queue.getOrNull(nextIdx) ?: return null
        val t = MixStore.get(this, pid, cur, next) ?: return null
        return Triple(t, next, nextIdx)
    }

    /** Drops any prepared Mix incoming player. An ACTIVATED prep
     *  is the live player and is never dropped here (activation
     *  clears [mixPrep] first, same contract as gapless). */
    private fun discardMixPrep() {
        mixArmingFor = null
        val prep = mixPrep
        mixPrep = null
        if (prep != null && !prep.activated) prep.holder.release()
    }

    /** Effective (lengthMs, outSkipMs) for [t] against an
     *  outgoing duration: the window (outSkip + length) may not
     *  exceed half the outgoing track, so a long custom on a
     *  short song shrinks instead of swallowing it. Null when
     *  not even a 1s window fits — the boundary then degrades
     *  to the styled fade-in on the normal play path. */
    private fun mixWindow(t: MixTransition, durMs: Long): Pair<Long, Long>? {
        var lenMs = t.lengthSec * 1000L
        val outMs = t.outSkipSec * 1000L
        if (durMs > 0) {
            val maxWindow = durMs / 2
            if (outMs + lenMs > maxWindow) lenMs = maxWindow - outMs
            if (lenMs < 1000) return null
        }
        return lenMs to outMs
    }

    /**
     * The Mix scheduler, on the same 500ms ticker as
     * [maybeArmGapless]. When a custom transition governs the
     * current pair, the incoming track is resolved + PREPARED
     * ahead of the overlap window (runway: the window plus 25s,
     * at least 45s; short tracks arm immediately, like gapless)
     * and STARTED at the window's first moment, so the two
     * tracks genuinely overlap for the transition's length —
     * with the outgoing's tail trimmed by the pair's outSkip.
     * If the prep is not ready when the window arrives, nothing
     * breaks: the outgoing ends, the normal play() path starts
     * the incoming, and the stored style still shapes its
     * entrance as a solo fade-in (see [onPlayerReady]).
     */
    private fun maybeArmMix() {
        val pair = currentMixPair()
        if (pair == null) {
            if (mixPrep != null || mixArmingFor != null) discardMixPrep()
            return
        }
        if (sleepAfterTrack || sleepAfterQueue || sleepFadeRunning || outPlayer != null) {
            // Sleep and already-running transitions own the
            // player; a Mix prep must never fight them.
            if (mixPrep != null || mixArmingFor != null) discardMixPrep()
            return
        }
        val (transition, next, _) = pair
        val p = player ?: return
        if (!p.isPlaying) return // a pause keeps the prep; the fire revalidates
        val dur = p.durationMs
        if (dur <= 0) return
        val window = mixWindow(transition, dur) ?: run {
            if (mixPrep != null || mixArmingFor != null) discardMixPrep()
            return
        }
        val (lenMs, outSkipMs) = window
        val remaining = dur - p.positionMs
        val cur = current ?: return
        val pairKey = MixStore.pairKey(cur, next)
        val prep = mixPrep
        if (prep != null) {
            if (prep.pairKey == pairKey) {
                maybeFireMix(prep, remaining, lenMs, outSkipMs)
                return
            }
            discardMixPrep()
        }
        if (mixArmingFor == pairKey) return // resolution in flight
        val prepRunway = maxOf(45_000L, lenMs + outSkipMs + 25_000L)
        val armWindow = if (dur <= 90_000) Long.MAX_VALUE else prepRunway
        if (remaining > armWindow) return
        mixArmingFor = pairKey
        val localFile = Downloads.localFile(this, next)
        when {
            next.source == SOURCE_LOCAL ->
                prepareMix(pairKey, next, next.id, null)
            localFile != null ->
                prepareMix(pairKey, next, localFile.absolutePath, null)
            next.source == SOURCE_YOUTUBE -> {
                val quality = effectiveQuality()
                // 0.6.20: same fix as the gapless prep — the
                // session's known-good cache first, then the
                // foreground ladder stages, with the untried
                // stages riding in the prep so a player rejection
                // advances instead of killing the overlap.
                val cached = StreamResolver.cachedGood(next.id, quality)
                val cachedUrl = cached?.url
                if (cached != null && cachedUrl != null) {
                    prepareMix(
                        pairKey, next, cachedUrl, cached, quality,
                        StreamResolver.youtubeStageLabels(), fromCache = true
                    )
                } else {
                    val labels = StreamResolver.youtubeStageLabels()
                    gaplessExecutor.execute {
                        var found: StreamResolver.Resolved? = null
                        var foundIdx = -1
                        for ((i, label) in labels.withIndex()) {
                            val r = try {
                                StreamResolver.resolveYoutubeStage(next.id, quality, label)
                            } catch (e: Exception) {
                                null
                            }
                            if (r?.url != null) {
                                found = r
                                foundIdx = i
                                break
                            }
                        }
                        runOnUiThread {
                            if (mixArmingFor != pairKey) return@runOnUiThread
                            val r = found
                            val url = r?.url
                            if (r == null || url == null) {
                                // No stage resolved: the boundary
                                // takes the normal path, never worse.
                                recordTransition("fallback: prep resolve failed", next)
                                mixArmingFor = null
                                return@runOnUiThread
                            }
                            prepareMix(
                                pairKey, next, url, r, quality,
                                labels.drop(foundIdx + 1)
                            )
                        }
                    }
                }
            }
            else ->
                prepareMix(
                    pairKey, next,
                    "https://api.audius.co/v1/tracks/" +
                        java.net.URLEncoder.encode(next.id, "UTF-8").replace("+", "%20") +
                        "/stream?app_name=arzxsh",
                    null
                )
        }
    }

    /** Builds the incoming player for a Mix transition and
     *  prepares it paused — construction mirrors [prepareGapless]
     *  exactly (matched-UA factory, audio attributes, wake mode,
     *  registry), because a prep built any other way would be
     *  rejected by the stream host or leak on teardown. */
    private fun prepareMix(
        pairKey: String,
        next: Track,
        uriString: String,
        resolved: StreamResolver.Resolved?,
        quality: String? = null,
        pendingStages: List<String> = emptyList(),
        fromCache: Boolean = false
    ) {
        if (!PlayerRegistry.isOwner(instanceId)) return
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(resolved?.userAgent ?: "arzxsh (Android)")
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setAllowCrossProtocolRedirects(false)
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this, httpFactory))
            )
            .build()
        exo.setAudioAttributes(
            Media3AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build(),
            true
        )
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        val holder = EnginePlayer(exo)
        PlayerRegistry.register(instanceId) { holder.release() }
        val prep = MixPrep(pairKey, next, holder, resolved, quality, pendingStages, fromCache)
        // Defensive (0.6.20): same overwrite guard as
        // prepareGapless — a non-null mixPrep here is always a
        // superseded prep; release it rather than orphan it.
        val staleMix = mixPrep
        if (staleMix != null) staleMix.holder.release()
        mixPrep = prep
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (holder.retired) return
                if (!prep.activated) {
                    if (state == Player.STATE_READY) prep.ready = true
                    return
                }
                if (holder !== player) return
                if (state == Player.STATE_ENDED) handleCompletion()
                else if (state == Player.STATE_READY) buffering = false
                refreshPlaybackUi()
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                if (holder.retired) return
                if (prep.activated && holder === player) refreshPlaybackUi()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (holder.retired) return
                if (!prep.activated) {
                    // 0.6.20: advance the ladder and re-prepare,
                    // exactly like the gapless prep — a single
                    // rejected stream no longer costs the overlap.
                    if (mixPrep === prep) advanceMixPrep(prep)
                } else if (holder === player) {
                    onPlayerFailed(holder, next, resolved, playToken, error)
                }
            }
        }
        holder.listener = listener
        exo.addListener(listener)
        try {
            val item = if (uriString.startsWith("/")) {
                MediaItem.fromUri(android.net.Uri.fromFile(java.io.File(uriString)))
            } else {
                MediaItem.fromUri(uriString)
            }
            exo.setMediaItem(item)
            // playWhenReady stays false: prepared and buffered,
            // silent until the window fires it.
            exo.prepare()
        } catch (e: Exception) {
            if (mixPrep === prep) discardMixPrep()
        }
    }

    /** 0.6.20: the Mix twin of [advanceGaplessPrep] — a rejected
     *  incoming stream walks the prep's remaining ladder stages
     *  and re-prepares, bounded by the stage list. The pair's
     *  arming key is kept during the walk so the ticker cannot
     *  start a competing resolve; a cache-sourced rejection
     *  evicts the cache entry. Silent throughout — worst case
     *  the boundary takes the normal path and the stored style
     *  still shapes the entrance as a solo fade-in. */
    private fun advanceMixPrep(prep: MixPrep) {
        val pairKey = prep.pairKey
        val next = prep.track
        val quality = prep.quality
        val stages = prep.pendingStages
        if (prep.fromCache && quality != null) {
            StreamResolver.forgetGood(next.id, quality)
        }
        // Detach the dead prep but keep mixArmingFor: the stage
        // walk below owns it now.
        if (mixPrep === prep) mixPrep = null
        prep.holder.release()
        if (quality == null || stages.isEmpty()) {
            recordTransition("fallback: prep stream rejected", next)
            if (mixArmingFor == pairKey) mixArmingFor = null
            return
        }
        gaplessExecutor.execute {
            var found: StreamResolver.Resolved? = null
            var foundIdx = -1
            for ((i, label) in stages.withIndex()) {
                val r = try {
                    StreamResolver.resolveYoutubeStage(next.id, quality, label)
                } catch (e: Exception) {
                    null
                }
                if (r?.url != null) {
                    found = r
                    foundIdx = i
                    break
                }
            }
            runOnUiThread {
                // Superseded while walking (queue change, pair
                // gone — each clears or replaces the arming key):
                // drop the result and touch nothing.
                if (mixArmingFor != pairKey) return@runOnUiThread
                val r = found
                val url = r?.url
                if (r == null || url == null) {
                    recordTransition("fallback: prep stream rejected", next)
                    mixArmingFor = null
                    return@runOnUiThread
                }
                prepareMix(pairKey, next, url, r, quality, stages.drop(foundIdx + 1))
            }
        }
    }

    /** Window reached: fire if the prep is ready and everything
     *  still lines up. A boundary already passed (remaining ≤ 0)
     *  belongs to the normal completion path, not to us. */
    private fun maybeFireMix(prep: MixPrep, remainingMs: Long, lenMs: Long, outSkipMs: Long) {
        if (!prep.ready || prep.activated) return
        if (remainingMs > lenMs + outSkipMs) return
        if (remainingMs <= 0) return
        fireMixTransition(prep, lenMs)
    }

    /** The overlap itself: the incoming player is installed as
     *  [player] and started at its in-point, silent; the outgoing
     *  becomes the crossfade's source deck, retired so its late
     *  STATE_ENDED can never advance the queue a second time;
     *  the styled tick then runs the pair's curve across the
     *  window. Bookkeeping matches a foreground play exactly
     *  (history, recents, ladder state), via the same lines
     *  [activateGapless] uses. */
    private fun fireMixTransition(prep: MixPrep, lenMs: Long) {
        val pair = currentMixPair()
        val p = player
        val cur = current
        if (pair == null || p == null || cur == null || !p.isPlaying || !prep.ready ||
            sleepAfterTrack || sleepAfterQueue || sleepFadeRunning || outPlayer != null
        ) {
            discardMixPrep()
            return
        }
        val (transition, next, nextIdx) = pair
        if (Downloads.key(next) != Downloads.key(prep.track) ||
            MixStore.pairKey(cur, next) != prep.pairKey
        ) {
            discardMixPrep()
            return
        }
        recordTransition("mix fired", next)
        flushListened()
        saveRecent(next)
        PlayHistory.record(this, next)
        ytTrack = next
        ytQuality = effectiveQuality()
        adoptPrepLadder(prep.resolved, prep.pendingStages, prep.fromCache)
        playToken++
        queueIndex = nextIdx
        prep.activated = true
        mixPrep = null
        mixArmingFor = null
        if (prep.resolved != null) {
            StreamResolver.rememberGood(next.id, effectiveQuality(), prep.resolved)
        }
        val old = p
        current = next
        player = prep.holder
        activePlayerTrack = next
        buffering = false
        old.retired = true
        if (fadeSource === old) fadeSource = null
        val inSkipMs = transition.inSkipSec * 1000L
        if (inSkipMs > 0) prep.holder.seekTo(inSkipMs)
        prep.holder.setVolume(0f)
        prep.holder.play()
        npLyrics = null
        npLyricsKey = null
        if (::lyricsOverlay.isInitialized && lyricsOverlay.visibility == View.VISIBLE) {
            hideLyrics()
            showLyrics()
        }
        npLyricIdx = -2
        lastNpLyricText = null
        refreshPlaybackUi()
        // refreshPlaybackUi synced the EQ onto the incoming
        // session, so a Rise override started now lands on the
        // incoming deck, not the outgoing one.
        beginStyledTransition(old, lenMs.toInt(), transition.style)
    }

    // ------------------------------------------------------------ queue order, shuffle, repeat

    /** Replaces the queue and rebuilds the play order around it. */
    private fun setQueue(newQueue: List<Track>, startIndex: Int = -1) {
        // New queue = new order: any gapless prep belongs to the
        // old one and is discarded (the fire-time revalidation is
        // the backstop, this is the prompt cleanup).
        discardGaplessPrep()
        // 0.6.19: same for a Mix prep, and the Mix context dies
        // with the queue — the playlist page's play paths claim
        // the new queue as theirs right after this returns.
        discardMixPrep()
        mixPlaylistId = null
        queue = newQueue
        manualIndices.clear()
        if (startIndex in newQueue.indices) {
            queueIndex = startIndex
        } else if (queueIndex !in newQueue.indices) {
            queueIndex = -1
        }
        rebuildOrder()
    }

    /** Play order is a permutation of queue indices: identity normally,
     *  current-first + shuffled rest while shuffle is on. */
    private fun rebuildOrder() {
        playOrder = if (shuffleOn && queue.isNotEmpty()) {
            val rest = queue.indices.filter { it != queueIndex }.shuffled()
            if (queueIndex in queue.indices) listOf(queueIndex) + rest else rest
        } else {
            queue.indices.toList()
        }
    }

    private fun currentOrderPos(): Int = playOrder.indexOf(queueIndex)

    private fun toggleShuffle() {
        shuffleOn = !shuffleOn
        rebuildOrder()
        refreshTransportStates()
        Toast.makeText(this, if (shuffleOn) "Shuffle on" else "Shuffle off", Toast.LENGTH_SHORT).show()
    }

    private fun smartShuffleOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("smart_shuffle", false)

    private fun toggleSmartShuffle() {
        val on = !smartShuffleOn()
        getPreferences(MODE_PRIVATE).edit().putBoolean("smart_shuffle", on).apply()
        Toast.makeText(
            this,
            if (on) "Smart Shuffle on: similar songs slip into your queue" else "Smart Shuffle off",
            Toast.LENGTH_SHORT
        ).show()
        if (on) current?.let { maybeSmartTopUp(it) }
    }

    private fun maybeSmartTopUp(seed: Track) {
        if (!smartShuffleOn() || smartBusy) return
        if (seed.source != SOURCE_YOUTUBE) return
        val pos = currentOrderPos()
        if (pos < 0) return
        if (playOrder.size - pos - 1 >= 2) return
        smartBusy = true
        val token = playToken
        playerExecutor.execute {
            var list: List<Track> = emptyList()
            try {
                list = YtmApi.radio(seed.id, 24)
            } catch (_: Throwable) {
            }
            runOnUiThread {
                smartBusy = false
                if (token != playToken) return@runOnUiThread
                if (!smartShuffleOn()) return@runOnUiThread
                if (current?.id != seed.id || current?.source != seed.source) {
                    return@runOnUiThread
                }
                val inQueue = queue.map { trackKey(it) }.toHashSet()
                val fresh = list.filter { trackKey(it) !in inQueue }.take(5)
                if (fresh.isEmpty()) return@runOnUiThread
                val startIdx = queue.size
                queue = queue + fresh
                val newOrder = playOrder.toMutableList()
                fresh.indices.forEach { newOrder.add(startIdx + it) }
                playOrder = newOrder
                fresh.forEach { smartPickKeys.add(trackKey(it)) }
                if (::queueOverlay.isInitialized &&
                    queueOverlay.visibility == View.VISIBLE
                ) {
                    showQueue()
                }
            }
        }
    }

    private fun toggleRepeat() {
        repeatMode = (repeatMode + 1) % 3
        refreshTransportStates()
        val msg = when (repeatMode) {
            1 -> "Repeat all"
            2 -> "Repeat one"
            else -> "Repeat off"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun refreshTransportStates() {
        if (::npShuffleBtn.isInitialized) {
            npShuffleBtn.setColorFilter(if (shuffleOn) accent else white55)
            npShuffleDot.visibility = if (shuffleOn) View.VISIBLE else View.INVISIBLE
        }
        if (::npRepeatBtn.isInitialized) {
            npRepeatBtn.setImageResource(
                if (repeatMode == 2) R.drawable.ic_repeat_one else R.drawable.ic_repeat
            )
            npRepeatBtn.setColorFilter(if (repeatMode > 0) accent else white55)
            npRepeatDot.visibility = if (repeatMode > 0) View.VISIBLE else View.INVISIBLE
        }
        if (::npSleepBtn.isInitialized) {
            val armed = sleepDeadline > System.currentTimeMillis() ||
                sleepAfterTrack || sleepAfterQueue
            npSleepBtn.setColorFilter(if (armed) accent else white55)
        }
    }

    /** End-of-track: repeat-one replays, otherwise advance through the
     *  play order, wrapping only under repeat-all. */
    private fun handleCompletion() {
        val t = current
        if (t == null) {
            refreshPlaybackUi()
            return
        }
        if (sleepAfterTrack) {
            // "End of track" sleep timer: stop here instead of advancing.
            sleepAfterTrack = false
            updateSleepLabel()
            refreshPlaybackUi()
            return
        }
        if (repeatMode == 2) {
            play(t)
            return
        }
        val pos = currentOrderPos()
        if (pos >= 0 && pos + 1 in playOrder.indices) {
            play(queue[playOrder[pos + 1]])
            return
        }
        if (repeatMode == 1 && playOrder.isNotEmpty()) {
            play(queue[playOrder[0]])
            return
        }
        // "End of queue" sleep timer: the queue ran out (no next
        // track, no repeat-all wrap), so stop here instead of
        // letting Autoplay extend the session forever.
        if (sleepAfterQueue) {
            sleepAfterQueue = false
            fadeOutAndPause()
            updateSleepLabel()
            return
        }
        // End of the queue: Autoplay continues with more like this
        // (radio for YouTube, trending for Audius) when enabled.
        if (autoplayOn()) {
            continueAutoplay()
            return
        }
        // Queue truly ended: nothing is resolving anymore.
        buffering = false
        updateBufferingUi()
        // Playback stopped for real: the media service ends with
        // it (a fresh play restarts it from startPlaybackInternal).
        lastPushedTrackKey = null
        lastPushedPlaying = null
        PlaybackService.stop(this)
        refreshPlaybackUi()
    }

    /**
     * Autoplay continuation at the end of a queue. YouTube queues grow
     * a radio around the last track; Audius queues continue with
     * trending tracks not already in the queue. Failures are announced
     * and playback simply stops — nothing is faked.
     */
    private fun continueAutoplay() {
        val t = current ?: return
        val token = playToken
        playerExecutor.execute {
            var more: List<Track> = emptyList()
            var err: String? = null
            try {
                more = if (t.source == SOURCE_YOUTUBE) {
                    YtmApi.radio(t.id)
                } else {
                    fetch("/tracks/trending?limit=25")
                        ?: throw RuntimeException("trending unavailable")
                }
            } catch (e: Throwable) {
                err = shortErr(e)
            }
            runOnUiThread {
                if (token != playToken) return@runOnUiThread
                val existing = queue.map { "${it.source}_${it.id}" }.toHashSet()
                val fresh = more.filterNot { "${it.source}_${it.id}" in existing }
                if (err != null) {
                    android.util.Log.e("Autoplay", "unavailable: $err")
                    Toast.makeText(this@MainActivity, "Autoplay unavailable right now.", Toast.LENGTH_LONG).show()
                    refreshPlaybackUi()
                    return@runOnUiThread
                }
                if (fresh.isEmpty()) {
                    refreshPlaybackUi()
                    return@runOnUiThread
                }
                setQueue(queue + fresh)
                play(fresh.first())
            }
        }
    }

    private fun playNext() {
        if (queue.isEmpty() || queueIndex < 0) return
        val pos = currentOrderPos()
        if (pos >= 0 && pos + 1 in playOrder.indices) {
            play(queue[playOrder[pos + 1]])
            return
        }
        if (repeatMode == 1 && playOrder.isNotEmpty()) {
            play(queue[playOrder[0]])
            return
        }
        Toast.makeText(this, "No next track", Toast.LENGTH_SHORT).show()
    }

    private fun playPrevious() {
        val p = player
        if (p != null && p.positionMs > 3000) {
            p.seekTo(0)
            return
        }
        if (queue.isEmpty() || queueIndex < 0) return
        val pos = currentOrderPos()
        if (pos > 0) {
            play(queue[playOrder[pos - 1]])
        } else {
            p?.seekTo(0)
        }
    }

    /** Inserts [track] to play right after the current track, keeping
     *  the shuffled order consistent. */
    private fun playNextInsert(track: Track) {
        if (queue.isEmpty() || queueIndex < 0) {
            setQueue(listOf(track), 0)
            play(track)
            return
        }
        val insertPos = queueIndex + 1
        val newQueue = queue.toMutableList()
        newQueue.add(insertPos, track)
        val pos = currentOrderPos()
        val newOrder = playOrder.map { if (it >= insertPos) it + 1 else it }.toMutableList()
        newOrder.add(if (pos >= 0) pos + 1 else newOrder.size, insertPos)
        val shifted = manualIndices.map { if (it >= insertPos) it + 1 else it }.toMutableSet()
        shifted.add(insertPos)
        manualIndices.clear()
        manualIndices.addAll(shifted)
        queue = newQueue
        playOrder = newOrder
        Toast.makeText(this, "Will play next", Toast.LENGTH_SHORT).show()
    }

    /** Adds [track] to the manual queue: stored at the end of the
     *  queue list, but its PLAY position is after the current track and
     *  any already manually queued tracks, before the source
     *  continuation (Spotify's Next in Queue rule). */
    private fun appendToQueue(track: Track, announce: Boolean = true) {
        if (queue.isEmpty()) {
            setQueue(listOf(track))
        } else {
            val newIndex = queue.size
            queue = queue + track
            manualIndices.add(newIndex)
            val pos = currentOrderPos()
            var insertAt = if (pos >= 0) pos + 1 else playOrder.size
            while (insertAt < playOrder.size && playOrder[insertAt] in manualIndices) insertAt++
            val newOrder = playOrder.toMutableList()
            newOrder.add(insertAt, newIndex)
            playOrder = newOrder
        }
        if (announce) Toast.makeText(this, "Added to queue", Toast.LENGTH_SHORT).show()
    }

    /**
     * Builds a YouTube Music radio queue around [seed]. When the seed
     * is the playing track it is NOT interrupted — it stays as queue
     * head and the radio tracks become what's next; for any other seed
     * playback switches to it with its radio behind it. Radio needs a
     * YouTube seed (the automix is keyed by video id).
     */
    private fun startRadioFor(seed: Track) {
        if (seed.source != SOURCE_YOUTUBE) {
            Toast.makeText(this, "Radio isn't available for this track", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Starting radio…", Toast.LENGTH_SHORT).show()
        val token = playToken
        val seedIsCurrent = current?.id == seed.id && current?.source == seed.source
        playerExecutor.execute {
            var list: List<Track> = emptyList()
            var err: String? = null
            try {
                list = YtmApi.radio(seed.id)
            } catch (t: Throwable) {
                err = shortErr(t)
            }
            runOnUiThread {
                if (token != playToken) return@runOnUiThread
                if (err != null) {
                    android.util.Log.e("Radio", "unavailable: $err")
                    Toast.makeText(this@MainActivity, "Radio unavailable right now.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val rest = list.filterNot { it.id == seed.id && it.source == seed.source }
                if (rest.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Radio unavailable right now.", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                setQueue(listOf(seed) + rest, 0)
                if (!seedIsCurrent) play(seed)
                Toast.makeText(
                    this@MainActivity,
                    "Radio on · ${queue.size} tracks queued",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun togglePlayback() {
        // A tap mid-crossfade settles the fade instantly, so pause /
        // resume always acts on ONE player at full volume.
        if (outPlayer != null || fadeStyle != null) finishCrossfadeNow()
        val active = player
        if (active == null) {
            // 0.6.3 (WS-C): a pause/stop intent while a tap-to-play
            // is still RESOLVING used to evaporate here, and the
            // track then autoplayed on READY against the user's
            // explicit pause ("after stopping it doesnt stop").
            // The intent is now recorded; the pending start
            // consumes it and lands paused.
            if (buffering || current != null) suppressPlayToken = playToken
            return
        }
        if (active.retired) {
            // This instance lost process ownership earlier (a
            // newer instance claimed it and the registry released
            // this player): restart the track honestly through
            // the normal play path instead of poking a corpse.
            val t = current
            if (t != null) play(t)
            return
        }
        if (active.isPlaying) {
            active.pause()
            Presence.post(this, "paused", current)
            // 0.6.14: a pause is a leave-point — bank the
            // reached position for Home's resume rings.
            current?.let {
                ListenProgress.record(this, it, active.positionMs, active.durationMs)
            }
            // A manual pause takes the timed sleep timer down
            // with it (0.6.8): mid-fade, the ramp is abandoned
            // and volume restored; merely armed, the deadline is
            // disarmed — a timer must never fire later against a
            // player the user deliberately paused and resumed.
            cancelTimedSleep()
            // A pause DISARMS the gapless boundary timer (0.6.3,
            // WS-C): fireGapless's own isPlaying revalidation is
            // the second lock; this is the first, so a paused
            // player can never be swapped out from under the user.
            gaplessFire?.let { handler.removeCallbacks(it) }
            gaplessFire = null
        } else {
            // ExoPlayer play() at the ENDED state is a no-op (unlike
            // MediaPlayer's start(), which restarted): rewind first.
            if (active.isEnded) active.seekTo(0)
            if (bridgeMuted) {
                // Resuming after an explicit stop (0.6.3): the
                // service + bridge mirror restart WITH the audio —
                // never one without the other (WS-D Bug B's rule).
                bridgeMuted = false
                lastPushedTrackKey = null
                lastPushedPlaying = null
                PlaybackService.start(this)
            }
            active.play()
            Presence.post(this, "playing", current)
        }
        // Scale pop on the glyph swap (spec §13.4), transform-only.
        // 0.6.9: the fixed 70/140ms two-step tween is the primary
        // press spring — snap to the pressed scale, spring back.
        // It also covers toggles that arrive with no local touch
        // (headset, widget, notification); the button's own
        // MotionPress uses the same spring, so the two compose.
        if (::npPlayButton.isInitialized && nowPlaying.visibility == View.VISIBLE) {
            npPlayButton.scaleX = 0.88f
            npPlayButton.scaleY = 0.88f
            Springs.scale(npPlayButton, 1f, 0.55f, 1500f, instant = springsOff())
        }
        refreshPlaybackUi()
    }

    /**
     * The one conclusive STOP (0.6.3, WS-C + WS-D). Media-session
     * stop, the service's ACTION_STOP and any future stop surface
     * all land here. End state, every time: no player playing, no
     * armed gapless prep able to fire, no pending resolution able
     * to start, the bridge snapshot cleared and the service ended
     * — audio and its controlling notification live and die
     * together, never one without the other.
     */
    private fun stopPlayback() {
        Presence.post(this, "stopped", null)
        if (outPlayer != null || fadeStyle != null) finishCrossfadeNow()
        // The conclusive stop ends the timed sleep timer too
        // (0.6.8): no deadline, no fade, volume whole — nothing
        // timed may outlive the stop.
        cancelTimedSleep()
        // Disarm the boundary: prep released, fire timer removed.
        discardGaplessPrep()
        discardMixPrep()
        gaplessFire?.let { handler.removeCallbacks(it) }
        gaplessFire = null
        // A stop while a NEW track is still resolving: the retired
        // outgoing player (audible during the fade window) dies
        // too, and the pending start is cancelled outright.
        fadeSource?.let { src ->
            src.pause()
            src.release()
        }
        fadeSource = null
        val p = player
        if (p != null) {
            p.pause()
        }
        // 0.6.13 audit fix (HIGH): the pending-start cancel used
        // to live in the else branch — a stop DURING a crossfade
        // (player non-null: the outgoing fading player; the new
        // track still resolving on the ladder) only paused, so
        // the late ladder callback started the new track over
        // the stop. While buffering, Stop ALWAYS suppresses and
        // invalidates, player or not.
        if (buffering || (p == null && current != null)) {
            // Nothing built yet (or still resolving): cancel the
            // pending start so the late READY cannot autoplay
            // (same rule as the mid-resolution pause in
            // togglePlayback).
            suppressPlayToken = playToken
            playToken++
        }
        lastPushedTrackKey = null
        lastPushedPlaying = null
        bridgeMuted = true
        PlaybackBridge.clearState()
        // The widget clears with the bridge (0.6.8): a stopped
        // player leaves a placeholder, never a stale track.
        ArzxshWidget.syncFromState(this, null)
        PlaybackService.stop(this)
        refreshPlaybackUi()
    }

    private fun isPlayingSafe(): Boolean = player?.isPlaying == true

    private fun refreshPlaybackUi() {
        val t = current
        val playing = isPlayingSafe()
        // Mini-player existence follows the track (0.6.15):
        // no track loaded, no mini player at all — the wrap
        // (bar + progress line) collapses and the tab bar sits
        // directly under the content. A loaded track (playing,
        // paused, or stopped-resumable) keeps the slim bar.
        // fitContentPadding re-runs off the bar's layout pass,
        // so the content inset tracks the collapse on its own.
        if (::miniWrap.isInitialized) {
            val want = if (t == null) View.GONE else View.VISIBLE
            if (miniWrap.visibility != want) miniWrap.visibility = want
        }
        miniPlayButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        miniPlayButton.contentDescription = if (playing) "Pause" else "Play"
        if (::npPlayButton.isInitialized) {
            npPlayButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            npPlayButton.contentDescription = if (playing) "Pause" else "Play"
        }
        updateVisualizerState()
        refreshTransportStates()
        refreshDownloadButton()
        // Apple signature detail (spec §13.3): the artwork breathes —
        // slightly smaller while paused, full size while playing.
        // 0.6.9: the fixed 260ms tween is a spring now (heavier
        // than the button springs — the artwork is the biggest
        // moving surface). Motion off sets the scale instantly, so
        // the state read (full = playing, shrunk = paused) survives
        // Reduce Motion instead of freezing wherever it was.
        if (::npArtwork.isInitialized && playing != artWasPlaying) {
            artWasPlaying = playing
            val s = if (playing) 1f else 0.92f
            Springs.scale(npArtwork, s, 0.78f, 380f, instant = springsOff())
        }
        if (t == null) return
        miniTitle.text = t.title
        miniArtist.text = t.artist
        // Small first, large as the fallback: a failed small thumbnail
        // must not leave the mini player artwork blank (v4 bug). The
        // mini player is a larger moment than a list row, so both
        // URLs are upgraded to a w226 variant (rows stay small).
        ArtworkLoader.load(
            sizedArtwork(t.artworkSmall, 226), miniArtwork,
            sizedArtwork(t.artworkLarge, 226), dp(84)
        )
        if (::npTitle.isInitialized) {
            npTitle.text = t.title
            npArtist.text = t.artist
            updateNpContext()
            // Hero art comes from the hi-res variant (heroArt) and
            // the blurred backdrop is generated FROM that image
            // (downscale, then blur), never by upscaling a thumbnail.
            val hero = heroArt(t)
            val npKey = t.id + "|" + (t.artworkLarge ?: t.artworkSmall ?: "")
            val trackChanged = npKey != lastNpArtKey
            lastNpArtKey = npKey
            // 0.6.13 audit fix: the hero decode request, the
            // blurred backdrop AND the seek reset now run ONLY
            // on a real track change — refreshPlaybackUi is
            // called on every play/pause/state change, and the
            // unguarded versions re-decoded the backdrop and
            // snapped an in-progress seek bar back to 0:00 on
            // every one of them.
            if (trackChanged) {
                ArtworkLoader.load(hero, npArtwork, heroFallbackArt(t), resources.displayMetrics.widthPixels) {
                    fadeInNpArtwork()
                }
                npSeek.progress = 0
                npElapsed.text = "0:00"
                lastNpElapsed = "0:00"
                npRemaining.text = fmt(t.duration * 1000)
                lastNpRemaining = npRemaining.text.toString()
            }
            updateHeart()
            if (::miniProgress.isInitialized) {
                lastMiniProgress = 0
                if (!buffering) miniProgress.progress = 0
            }
            if (trackChanged) {
                // New track: lyric line + preview card refetch, and
                // the ambient glow retargets to the new artwork.
                fetchNpLyrics(t)
                requestAmbient(t)
            }
        }
        if (::lyricsOverlay.isInitialized && LyricsFollow.shouldFollow(
                lyricsOverlay.visibility == View.VISIBLE,
                lyricsTrack?.let { Downloads.key(it) },
                Downloads.key(t)
            )
        ) {
            showLyrics(followTrackChange = true)
        }
        // Built-in EQ follows the player (0.6.8): re-attach the
        // effects when the audio session changes. Owner-only,
        // like the bridge below — a stale instance must never
        // wire effects onto its dead session over the live one.
        if (PlayerRegistry.isOwner(instanceId)) {
            eqController.sync(player?.audioSessionId ?: 0)
        }
        // Media notification + session mirror (0.6.1): pushed
        // from this one funnel, change-guarded inside.
        pushPlaybackState()
    }

    // ------------------------------------------------- v6.1: background playback

    /** Last snapshot pushed to [PlaybackBridge] (change guard:
     *  the service re-renders only on a real change). */
    private var lastPushedTrackKey: String? = null
    private var lastPushedPlaying: Boolean? = null
    private var notifPermRequested = false

    private fun pushPlaybackState() {
        // A stale instance never writes the bridge (0.6.3, WS-D):
        // its snapshots are how a ghost track kept rendering as
        // PLAYING in the shade over the live "Nothing playing".
        if (!PlayerRegistry.isOwner(instanceId)) return
        // Nor does a stopped one (WS-C): the stop cleared the
        // bridge on purpose; nothing re-renders until a real
        // start un-mutes it.
        if (bridgeMuted) return
        val t = current ?: return
        val playing = isPlayingSafe()
        val key = Downloads.key(t)
        if (key == lastPushedTrackKey && playing == lastPushedPlaying) return
        lastPushedTrackKey = key
        lastPushedPlaying = playing
        PlaybackBridge.push(
            PlaybackBridge.State(
                title = t.title,
                artist = t.artist,
                artworkUrl = t.artworkSmall ?: t.artworkLarge,
                isPlaying = playing,
                durationMs = player?.durationMs?.takeIf { it > 0 } ?: (t.duration * 1000L),
                positionMs = player?.positionMs?.takeIf { it >= 0 } ?: 0L,
                hasNext = expectedNextIndex() != null || manualIndices.isNotEmpty(),
                hasPrev = queueIndex > 0 || currentOrderPos() > 0,
                trackKey = key
            )
        )
        // Home-screen widget (0.6.8): mirrors this same snapshot
        // through the same funnel, change guard and ownership
        // rule — it can never show a track the bridge doesn't.
        ArzxshWidget.syncFromState(this, PlaybackBridge.state)
    }

    /** POST_NOTIFICATIONS, asked once per process at first play
     *  with the honest one-liner. Denial changes nothing about
     *  playback: the service still runs, the system just hides
     *  its notification. */
    private fun requestNotifPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        if (notifPermRequested) return
        notifPermRequested = true
        Toast.makeText(
            this,
            "Allow notifications to get playback controls on your lock screen",
            Toast.LENGTH_LONG
        ).show()
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7718)
    }

    /**
     * The mini player's equalizer has ONE source of truth: it shows
     * only when the Visualizer setting is on AND audio is actually
     * playing. (v4 drove it from the setting alone, so the bars
     * "played" next to a pause-state play button.)
     */
    // --------------------------------------- visualizer (0.6.7)

    private fun vizBarsEnabled(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Visualizer", true)

    private fun updateVisualizerState() {
        if (!::visualizerView.isInitialized) return
        // 0.6.7: no capture session to sync — the bars exist exactly
        // while the setting is on AND audio is actually playing,
        // and the pulse phase is read from the player's position.
        val show = vizBarsEnabled() && isPlayingSafe()
        visualizerView.visibility = if (show) View.VISIBLE else View.GONE
        setVisualizerPulsing(show)
    }

    /** One shared animator pulses every registered visualizer bar
     *  set with per-bar phase offsets: transform-only scaleY, no
     *  layout passes, no per-frame allocation. Since 0.6.7 the
     *  phase is derived from the audible player's POSITION (one
     *  bar cycle per 1150ms of playback), so the motion is
     *  genuinely playback-driven — it freezes when the stream
     *  stalls and stops with the track — with no audio capture.
     *  Stops flat (scaleY 1) when off; Reduce Motion keeps the
     *  bars static. */
    private fun setVisualizerPulsing(on: Boolean) {
        if (on && !reduceMotion()) {
            if (visualizerAnimator?.isRunning == true) return
            val anim = visualizerAnimator ?: ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
                duration = 1150
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { a ->
                    // The decorative pulse writes at ~30fps, not
                    // the animator's ~60 (0.6.3, audit S4): half
                    // the transform writes, visually identical at
                    // a 1150ms period, kind on the G95.
                    val now = SystemClock.uptimeMillis()
                    if (now - lastPulseWriteMs < 33) return@addUpdateListener
                    lastPulseWriteMs = now
                    // 0.6.7: phase from the playback position, not
                    // the animator's clock; the animator is only
                    // the frame ticker now. Fallback to the
                    // animator value if no player is up yet.
                    val posMs = player?.positionMs ?: -1L
                    val phase = if (posMs >= 0L) {
                        ((posMs % 1150L).toFloat() / 1150f) * (2 * Math.PI).toFloat()
                    } else {
                        a.animatedValue as Float
                    }
                    applyVisualizerPhase(miniVisualizerBars, phase)
                    for (set in visualizerBarSets) {
                        if (set.firstOrNull()?.isAttachedToWindow == true) {
                            applyVisualizerPhase(set, phase)
                        }
                    }
                }
                visualizerAnimator = this
            }
            anim.start()
        } else {
            visualizerAnimator?.cancel()
            applyVisualizerPhase(miniVisualizerBars, -1f)
            for (set in visualizerBarSets) applyVisualizerPhase(set, -1f)
        }
    }

    private fun applyVisualizerPhase(bars: Array<View>?, phase: Float) {
        if (bars == null) return
        for (i in bars.indices) {
            bars[i].scaleY = if (phase < 0f) 1f
            else 0.4f + 0.6f * (0.5f + 0.5f * kotlin.math.sin(phase + i * 1.35f))
        }
    }

    /** Track-change artwork entrance on Now Playing: fade + settle
     *  with iOS easing over ~340ms — a real animator, not ticker
     *  steps. Skipped under Reduce Motion. */
    private fun fadeInNpArtwork() {
        if (reduceMotion() || !::npArtwork.isInitialized) return
        // The breathing spring must never fight the entrance
        // tween for the same properties (0.6.9): cancel it first,
        // and land the entrance on the breathing target for the
        // live play state, not a hard-coded 1f.
        Springs.cancel(npArtwork)
        npArtwork.animate().cancel()
        npArtwork.alpha = 0f
        npArtwork.scaleX = 0.965f
        npArtwork.scaleY = 0.965f
        val s = if (isPlayingSafe()) 1f else 0.92f
        npArtwork.animate().alpha(1f).scaleX(s).scaleY(s)
            .setDuration(340).setInterpolator(iosEase).start()
    }

    // ------------------------------------------------------------ v6: buffering indicators

    /** Pushes [buffering] into the mini player progress bar (it goes
     *  indeterminate) and the Now Playing play-button spinner. */
    private fun updateBufferingUi() {
        if (::miniProgress.isInitialized) {
            miniProgress.isIndeterminate = buffering
            if (!buffering) miniProgress.progress = lastMiniProgress.coerceAtLeast(0)
        }
        if (::npBuffering.isInitialized) {
            npBuffering.visibility =
                if (buffering && ::nowPlaying.isInitialized &&
                    nowPlaying.visibility == View.VISIBLE
                ) View.VISIBLE else View.GONE
        }
    }

    // ------------------------------------------------------------ v6: ambient artwork color

    /** Requests the ambient color for [t]'s artwork (cached per
     *  track) and crossfades the Now Playing glow. Extraction runs
     *  on the artwork pool thread; only the finished color crosses
     *  to the UI thread. */
    private fun requestAmbient(t: Track) {
        val key = Downloads.key(t)
        ambientKey = key
        if (!ambientOn()) {
            ambientColor = null
            ambientPalette = null
            applyAmbient(animate = false)
            return
        }
        val cached = ambientCache[key]
        val cachedPalette = ambientPaletteCache[key]
        if (cached != null && cachedPalette != null) {
            ambientColor = cached
            ambientPalette = cachedPalette
            applyAmbient(animate = true)
            return
        }
        ambientPalette = null
        ArtworkLoader.loadAmbientColor(heroArt(t) ?: t.artworkSmall) { color ->
            if (ambientKey != key) return@loadAmbientColor
            if (color != null) ambientCache[key] = color
            ambientColor = color
            applyAmbient(animate = true)
        }
        ArtworkLoader.loadAmbientPalette(heroArt(t) ?: t.artworkSmall) { palette ->
            if (ambientKey != key) return@loadAmbientPalette
            if (palette != null) ambientPaletteCache[key] = palette
            ambientPalette = palette
            applyAmbient(animate = false)
        }
    }

    /** Renders the radial ambient glow behind Now Playing; the
     *  lyrics overlay (when open) takes the solid ambient color.
     *  Toggle OFF or no usable color = the neutral player. */
    private fun applyAmbient(animate: Boolean) {
        chromeBlurViews.forEach { it.invalidate() }
        if (!::npAmbient.isInitialized) return
        val c = if (ambientOn()) ambientColor else null
        npAmbient.background = npGradient(c)
        npAmbient.visibility = View.VISIBLE
        npAmbient.alpha = 1f
        updateNpLyricsCard()
        if (::lyricsOverlay.isInitialized && lyricsOverlay.visibility == View.VISIBLE) {
            if (c == null) lyricsOverlay.setBackgroundColor(bgColor)
            else lyricsOverlay.background = lyricsBackdrop()
        }
    }

    private fun npGradient(c: Int?): GradientDrawable {
        val top: Int
        val mid: Int
        if (c == null) {
            top = tintWithAccent(Color.rgb(10, 10, 10), 0.10f)
            mid = Color.rgb(5, 5, 5)
        } else {
            val hsv = FloatArray(3)
            Color.colorToHSV(c, hsv)
            hsv[1] = hsv[1].coerceAtMost(0.72f)
            hsv[2] = hsv[2].coerceAtMost(0.40f)
            val capped = Color.HSVToColor(hsv)
            top = Color.rgb(
                (Color.red(capped) * 0.92f + Color.red(accent) * 0.08f).toInt(),
                (Color.green(capped) * 0.92f + Color.green(accent) * 0.08f).toInt(),
                (Color.blue(capped) * 0.92f + Color.blue(accent) * 0.08f).toInt()
            )
            mid = Color.rgb(
                (Color.red(top) * 0.45f).toInt(),
                (Color.green(top) * 0.45f).toInt(),
                (Color.blue(top) * 0.45f).toInt()
            )
        }
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, mid, Color.rgb(2, 2, 2), Color.BLACK)
        )
    }

    /** The lyrics page backdrop (0.6.14): a FULLY OPAQUE
     *  gradient built from the current artwork's two palette
     *  colors — primary at the top, secondary through the
     *  middle, settling into a deep opaque mix at the bottom.
     *  Opaque is the point: the old shared wash carried alpha
     *  stops (235/150), so Now Playing's own title and lyric
     *  line ghosted THROUGH it — the doubled text and the
     *  faint duplicate line in Arz's screenshot — and the
     *  blurred NP backdrop showing through read as "the
     *  lyrics page is just a blur". No photo, no blur, no
     *  transparency: color only. Falls back to a one-color
     *  opaque gradient, then the plain background. */
    private fun lyricsBackdrop(): Drawable {
        val p = ambientPalette
        val c = ambientColor
        return when {
            p != null -> GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    p.first,
                    p.second,
                    Color.rgb(
                        (Color.red(p.second) * 0.45f + Color.red(bgColor) * 0.55f).toInt(),
                        (Color.green(p.second) * 0.45f + Color.green(bgColor) * 0.55f).toInt(),
                        (Color.blue(p.second) * 0.45f + Color.blue(bgColor) * 0.55f).toInt()
                    )
                )
            )
            c != null -> GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    c,
                    Color.rgb(
                        (Color.red(c) * 0.55f + Color.red(bgColor) * 0.45f).toInt(),
                        (Color.green(c) * 0.55f + Color.green(bgColor) * 0.45f).toInt(),
                        (Color.blue(c) * 0.55f + Color.blue(bgColor) * 0.45f).toInt()
                    ),
                    bgColor
                )
            )
            else -> android.graphics.drawable.ColorDrawable(bgColor)
        }
    }

    // ------------------------------------------------------------ v6: Now Playing lyrics

    /** The track's effective lyric offset: its own value when set,
     *  else the global default from Settings. */
    private fun npOffsetMs(t: Track): Long = LyricOffsets.effectiveMs(this, t)

    /** Index of the synced line sounding at [posMs] with [offsetMs]
     *  applied (effective line time = lineTimeMs − offsetMs). -1
     *  before the first line. Reads real player position only —
     *  no proportion-of-duration math anywhere. */
    private fun currentLyricIndex(lines: List<LyriTimber>, posMs: Long, offsetMs: Long): Int =
        lines.indexOfLast { it.timeMs - offsetMs <= posMs }

    /** Fetches (LRCLIB-cached) lyrics for the Now Playing surfaces:
     *  the lyric line above the title and the preview card. Silent
     *  on failure: the player never prints lyric errors. */
    private fun fetchNpLyrics(t: Track) {
        val key = Downloads.key(t)
        if (key == npLyricsKey && npLyrics != null) {
            updateNpLyricViews()
            return
        }
        npLyricsKey = key
        npLyrics = null
        npLyricIdx = -2
        lastNpLyricText = null
        updateNpLyricViews()
        lyricsExecutor.execute {
            val data = try {
                Lyrics.fetch(this@MainActivity, t)
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (npLyricsKey != key) return@runOnUiThread
                npLyrics = data
                npLyricIdx = -2
                updateNpLyricViews()
            }
        }
    }

    private fun updateNpLyricsCard() {
        if (!::npLyricsCard.isInitialized) return
        val has = !npLyrics?.synced.isNullOrEmpty()
        npLyricsCard.visibility = if (has) View.VISIBLE else View.GONE
        if (!has) return
        val base = (if (ambientOn()) ambientColor else null) ?: accent
        val hsv = FloatArray(3)
        Color.colorToHSV(base, hsv)
        hsv[1] = hsv[1].coerceAtMost(0.75f)
        hsv[2] = hsv[2].coerceIn(0.22f, 0.42f)
        npLyricsCard.background = GradientDrawable().apply {
            setColor(Color.HSVToColor(hsv))
            cornerRadius = dp(12).toFloat()
        }
        updateNpLyricLine()
    }

    private fun updateNpLyricViews() {
        if (!::npLyricLine.isInitialized) return
        updateNpLyricsCard()
    }

    /** Crossfades a Now Playing lyric surface to [newText]
     *  (0.6.14): the old line fades out over the first third,
     *  the text swaps at the bottom of the fade, and the new
     *  line fades in while rising a few dp — the hard text cut
     *  these surfaces used to make is gone, on the under-cover
     *  line and the preview card alike. [getAnim]/[setAnim]
     *  access the surface's animator slot so a fast line change
     *  cancels the previous fade instead of fighting it (the
     *  cancelled fade's end callback still lands ITS swap, then
     *  the new fade proceeds — the newest text always wins).
     *  Motion off = direct set, fully landed. */
    private fun swapLyricText(
        tv: TextView,
        newText: String,
        getAnim: () -> ValueAnimator?,
        setAnim: (ValueAnimator?) -> Unit
    ) {
        if (tv.text.toString() == newText) return
        getAnim()?.cancel()
        if (springsOff()) {
            tv.text = newText
            tv.alpha = 1f
            tv.translationY = 0f
            setAnim(null)
            return
        }
        var swapped = false
        fun doSwap() {
            if (!swapped) {
                swapped = true
                tv.text = newText
            }
        }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = iosEase
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                if (f < 0.35f) {
                    tv.alpha = 1f - f / 0.35f
                } else {
                    doSwap()
                    val g = (f - 0.35f) / 0.65f
                    tv.alpha = g
                    tv.translationY = dp(5).toFloat() * (1f - g)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    doSwap()
                    tv.alpha = 1f
                    tv.translationY = 0f
                }
            })
        }
        setAnim(anim)
        anim.start()
    }

    /** Moves the Now Playing lyric line + preview card to the line
     *  at the player's REAL position. Change-guarded: no view
     *  writes when the sounding line did not change. Called from
     *  the 500ms progress ticker and after seeks. */
    private fun updateNpLyricLine() {
        val t = current ?: return
        val lines = npLyrics?.synced ?: return
        if (lines.isEmpty() || !::npLyricLine.isInitialized) return
        val pos = player?.positionMs ?: return
        val idx = currentLyricIndex(lines, pos, npOffsetMs(t))
        if (idx == npLyricIdx) return
        npLyricIdx = idx
        val cur = lines.getOrNull(idx)?.text?.ifEmpty { "♪" } ?: "♪"
        if (cur != lastNpLyricText) {
            lastNpLyricText = cur
            // 0.6.14: crossfade + rise, never a hard text cut.
            swapLyricText(npLyricLine, cur, { npLyricFadeLine }, { npLyricFadeLine = it })
        }
        // Same halo as the full lyrics view, smaller radius: these
        // lines always show the CURRENT line, so the glow is simply
        // re-asserted on each line change (the change guard above
        // keeps it off the per-tick path).
        setLyricGlow(npLyricLine, 10)
    }

    // ------------------------------------------------- v6.1: lyric glow

    /**
     * Halo color for the CURRENT lyric line (0.6.1, from Arz's
     * inspo board): the ambient artwork color when ambience is on,
     * else the theme accent — lightened 55% toward white so the
     * halo stays luminous without ever dropping the line's own
     * contrast: the glow sits AROUND full-bright white text, it
     * never replaces the text color.
     */
    private fun lyricGlowColor(): Int {
        val base = (if (ambientOn()) ambientColor else null) ?: accent
        fun lift(c: Int) = (c + (255 - c) * 0.55f).toInt().coerceIn(0, 255)
        return Color.rgb(lift(Color.red(base)), lift(Color.green(base)), lift(Color.blue(base)))
    }

    /** Applies (radius > 0) or clears (radius = 0) the glow shadow
     *  on a lyric line. Static effect — set only when the current
     *  line CHANGES, never per frame, and Reduce Motion does not
     *  gate it. */
    private fun setLyricGlow(tv: TextView, radiusDp: Int) {
        if (radiusDp <= 0) {
            tv.setShadowLayer(0f, 0f, 0f, 0)
        } else {
            tv.setShadowLayer(dp(radiusDp).toFloat(), 0f, 0f, lyricGlowColor())
        }
    }

    // ------------------------------------------------------------ user settings (single read points)

    /**
     * Active music source: "youtube" (primary, Audius only as the
     * automatic fallback), "audius" (Audius only — no YouTube calls
     * at all), or "both" (merged, YouTube first). Set from Settings
     * or the Search screen's segmented control; both stay in sync
     * because both read/write this one preference.
     */
    private fun sourceMode(): String =
        getPreferences(MODE_PRIVATE).getString("source_mode", "youtube") ?: "youtube"

    private fun setSourceMode(mode: String) {
        getPreferences(MODE_PRIVATE).edit().putString("source_mode", mode).apply()
    }

    private fun sourceModeName(mode: String): String = when (mode) {
        "audius" -> "Community"
        "both" -> "Both"
        else -> "Main catalog"
    }

    private fun streamQuality(): String =
        getPreferences(MODE_PRIVATE).getString("stream_quality", "normal") ?: "normal"

    private fun dataSaverOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Data saver", false)

    /** The quality the resolver actually uses: Data saver wins. */
    private fun effectiveQuality(): String = if (dataSaverOn()) "data" else streamQuality()

    /** The stored Download quality choice (0.6.11): "streaming"
     *  (follow the streaming quality, the pre-0.6.11 behavior),
     *  or an explicit "data" / "normal" / "high" for downloads
     *  only. Streaming keeps its own setting either way. */
    private fun downloadQualityPref(): String =
        getPreferences(MODE_PRIVATE).getString("download_quality", "streaming") ?: "streaming"

    private fun setDownloadQuality(q: String) {
        getPreferences(MODE_PRIVATE).edit().putString("download_quality", q).apply()
    }

    /** The quality downloads resolve at (0.6.11): the Download
     *  quality choice, with Data saver mode still winning over
     *  everything — it is the app's global low-data switch. */
    private fun effectiveDownloadQuality(): String {
        if (dataSaverOn()) return "data"
        val pref = downloadQualityPref()
        return if (pref == "streaming") streamQuality() else pref
    }

    private fun autoplayOn(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Autoplay", true)

    private fun reduceMotion(): Boolean =
        getPreferences(MODE_PRIVATE).getBoolean("setting_Reduce motion", false)

    /** Motion master check for the 0.6.9 spring system: the app's
     *  Reduce Motion setting OR the system animator duration
     *  scale at 0 (accessibility / developer options) both mean
     *  springs resolve instantly — callers pass this as the
     *  Springs instant flag. The scale is read from Settings
     *  (API 17+) because ValueAnimator.getDurationScale() is
     *  API 33 and minSdk is 26 (CI lint NewApi). */
    private fun springsOff(): Boolean {
        if (reduceMotion()) return true
        val scale = try {
            Settings.Global.getFloat(
                contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            )
        } catch (_: Throwable) {
            1f
        }
        return scale == 0f
    }

    /** Artwork URL for large surfaces; Data saver downgrades to the
     *  small rendition instead of prefetching full-size art. */
    private fun largeArt(t: Track): String? =
        if (dataSaverOn()) t.artworkSmall ?: t.artworkLarge else t.artworkLarge ?: t.artworkSmall

    /**
     * Rewrites a googleusercontent artwork URL's size segment to
     * [width] px. YouTube Music serves these images at essentially
     * any size — the size lives IN the URL (=w60-h60…) — and
     * search/catalog results carry tiny ones (the thumbnail array
     * often tops out at w120). Loading that URL unchanged for Now
     * Playing stretched a 120px image across the whole screen: the
     * "low quality cover art" Arz flagged (2026-11-07). URLs with no
     * size segment (ytimg, Audius CDN, local files) pass through.
     */
    private fun sizedArtwork(url: String?, width: Int): String? =
        ArtworkLoader.sized(url, width)

    /** Hero artwork for Now Playing and its blurred backdrop: the
     *  largest variant the URL offers (w1080), so the full-screen
     *  art AND the blur are generated from a real high-resolution
     *  image, never an upscaled thumbnail. Data saver keeps the
     *  small rendition, honestly trading quality for bytes. */
    private fun heroArt(t: Track): String? =
        if (dataSaverOn()) t.artworkSmall ?: t.artworkLarge
        else ArtworkLoader.bestLarge(t.artworkSmall, t.artworkLarge, 1080)

    private fun heroFallbackArt(t: Track): String? =
        if (dataSaverOn()) t.artworkLarge
        else ArtworkLoader.fallbackLarge(t.artworkSmall, t.artworkLarge, 1080)

    /** Artwork URL for page headers and banners (album, artist,
     *  playlist pages): the w1080 rendition, same as Now Playing.
     *  These surfaces used to load the RAW catalog URL — often
     *  w226 — and, because their loads run before layout params
     *  exist, also decoded at the loader's 512px default on a
     *  1080px-wide screen: the "album art is not HD" Arz flagged
     *  again 2026-11-09. Callers must also pass an explicit
     *  target size so the decode bucket matches the surface.
     *  Data saver keeps the small rendition. */
    private fun headerArtUrl(large: String?, small: String?): String? =
        if (dataSaverOn()) small ?: large
        else ArtworkLoader.bestLarge(small, large, 1080)

    // ---------------------------------------------------------------- menus, queue screen, sleep timer, downloads

    private fun buildMenuOverlay(root: FrameLayout) {
        menuOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(
                if (glassOn()) Color.argb(105, 0, 0, 0) else Color.argb(150, 0, 0, 0)
            )
            setOnClickListener { hideMenu() }
        }
        menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (glassOn()) GlassBlurDrawable(
                dp(28).toFloat(), dp(1).toFloat(),
                { sheetBlurBmp },
                { glassTinted(Color.argb(188, 36, 36, 44)) },
                { Color.argb(80, 255, 255, 255) },
                highlight = true
            ) else solidBg(28f, Color.rgb(40, 40, 40))
            setPadding(dp(8), dp(10), dp(8), dp(10))
            elevation = dp(16).toFloat()
            isClickable = true // absorb taps; only the dim backdrop dismisses
        }
        menuTitle = label("", 13.5f, white50, boldTf).apply {
            setPadding(dp(14), dp(6), dp(14), dp(8))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        menuHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(6), dp(14), dp(12))
        }
        menuHeaderArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 6)
        }
        menuHeader.addView(menuHeaderArt, LinearLayout.LayoutParams(dp(56), dp(56)))
        val menuHeaderText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        menuHeaderTitle = label("", 17f, Color.WHITE, boldTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        menuHeaderArtist = label("", 14f, white55).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        menuHeaderContext = label("", 12.5f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        menuHeaderText.addView(menuHeaderTitle)
        menuHeaderText.addView(menuHeaderArtist)
        menuHeaderText.addView(menuHeaderContext)
        menuHeader.addView(menuHeaderText, LinearLayout.LayoutParams(0, -2, 1f))
        menuList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        menuScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(menuList, LinearLayout.LayoutParams(-1, -2))
        }
        val grabber = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(90, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
        }
        val grabLp = LinearLayout.LayoutParams(dp(36), dp(5))
        grabLp.gravity = Gravity.CENTER_HORIZONTAL
        grabLp.topMargin = dp(2)
        grabLp.bottomMargin = dp(8)
        menuPanel.addView(grabber, grabLp)
        menuPanel.addView(menuHeader)
        menuPanel.addView(menuTitle)
        menuPanel.addView(menuScroll, LinearLayout.LayoutParams(-1, -2))
        val pLp = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        pLp.setMargins(dp(10), 0, dp(10), dp(10))
        menuOverlay.addView(menuPanel, pLp)
        root.addView(menuOverlay, FrameLayout.LayoutParams(-1, -1))
    }

    /** Bottom-sheet menu used for track actions, the Now Playing
     *  more menu, and the sleep timer picker. */
    private fun fitMenuHeight(contentDp: Int, resetScroll: Boolean = true) {
        val cap = (resources.displayMetrics.heightPixels * 0.68f).toInt()
        val y = if (resetScroll) 0 else menuScroll.scrollY
        menuScroll.layoutParams = LinearLayout.LayoutParams(
            -1, minOf(dp(contentDp), cap)
        )
        menuScroll.post { menuScroll.scrollTo(0, y) }
    }

    private fun showMenu(title: String?, items: List<Pair<String, () -> Unit>>) {
        ensureOverlays()
        if (::menuHeader.isInitialized) menuHeader.visibility = View.GONE
        fitMenuHeight(items.size * 52)
        captureSheetBlur { if (::menuPanel.isInitialized) menuPanel.invalidate() }
        if (title.isNullOrEmpty()) {
            menuTitle.visibility = View.GONE
        } else {
            menuTitle.visibility = View.VISIBLE
            menuTitle.text = title
        }
        menuList.removeAllViews()
        items.forEachIndexed { i, (text, action) ->
            if (i > 0) {
                val h = View(this).apply { setBackgroundColor(Color.argb(20, 255, 255, 255)) }
                val lp = LinearLayout.LayoutParams(-1, 1)
                lp.setMargins(dp(14), 0, dp(14), 0)
                menuList.addView(h, lp)
            }
            val row = label(text, 16.5f, Color.WHITE).apply {
                setPadding(dp(14), dp(13), dp(14), dp(13))
                isClickable = true
                rippleRect()
                setOnClickListener {
                    hideMenu()
                    action()
                }
            }
            menuList.addView(row)
        }
        menuOverlay.visibility = View.VISIBLE
        if (springsOff()) {
            menuOverlay.alpha = 1f
            menuPanel.translationY = 0f
            return
        }
        // 0.6.9 sheet entrance: the dim fades in on a spring while
        // the panel springs up from a 28dp offset — a decay
        // entrance (fast attack, soft settle) replacing the
        // alpha-only 150ms fade + fixed 220ms decelerate slide.
        menuOverlay.alpha = 0f
        Springs.alpha(menuOverlay, 1f, 0.9f, 700f, instant = false)
        menuPanel.translationY = dp(28).toFloat()
        Springs.translationY(menuPanel, 0f, 0.82f, 620f, instant = false)
    }

    private fun hideMenu() {
        if (::menuOverlay.isInitialized) {
            Springs.cancel(menuOverlay)
            Springs.cancel(menuPanel)
            menuOverlay.visibility = View.GONE
        }
    }

    private class NpMenuRow(
        val header: String? = null,
        val iconRes: Int = 0,
        val text: String = "",
        val value: String? = null,
        val accentIcon: Boolean = false,
        val stayOpen: Boolean = false,
        val action: () -> Unit = {}
    )

    private fun renderNpMenu(animate: Boolean) {
        val t = current ?: return
        ensureOverlays()
        if (animate) captureSheetBlur { if (::menuPanel.isInitialized) menuPanel.invalidate() }
        menuTitle.visibility = View.GONE
        menuHeader.visibility = View.VISIBLE
        menuHeaderTitle.text = t.title
        menuHeaderArtist.text = t.artist
        menuHeaderArtist.visibility = if (t.artist.isEmpty()) View.GONE else View.VISIBLE
        val contextText = when {
            npContextName.isNotEmpty() && npContextName != t.artist ->
                "Playing from " +
                    (if (npContextKind.isEmpty()) npContextName
                    else "$npContextKind · $npContextName")
            else -> ""
        }
        menuHeaderContext.text = contextText
        menuHeaderContext.visibility = if (contextText.isEmpty()) View.GONE else View.VISIBLE
        ArtworkLoader.load(
            sizedArtwork(t.artworkSmall, 226), menuHeaderArt,
            sizedArtwork(t.artworkLarge, 226), dp(112)
        )
        val fav = isFavorite(t)
        val downloaded = Downloads.isDownloaded(this, t)
        val downloading = Downloads.isActive(t)
        val sleepArmed = sleepDeadline > System.currentTimeMillis() ||
            sleepAfterTrack || sleepAfterQueue
        val sleepValue = when {
            sleepDeadline > System.currentTimeMillis() ->
                fmt((sleepDeadline - System.currentTimeMillis()).toInt()) + " left"
            sleepAfterTrack -> "After track"
            sleepAfterQueue -> "After queue"
            else -> "Off"
        }
        val rows = mutableListOf<NpMenuRow>()
        rows += NpMenuRow(header = "TRACK")
        rows += NpMenuRow(
            iconRes = if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline,
            text = if (fav) "Favorited" else "Favorite",
            accentIcon = fav,
            stayOpen = true
        ) { toggleFavorite() }
        rows += NpMenuRow(iconRes = R.drawable.ic_add_circle, text = "Add to Playlist") {
            showAddToPlaylist(t)
        }
        rows += NpMenuRow(
            iconRes = if (downloaded) R.drawable.ic_downloaded else R.drawable.ic_download,
            text = when {
                downloading -> "Downloading"
                downloaded -> "Remove Download"
                else -> "Download"
            },
            value = if (downloaded) "On device" else null,
            accentIcon = downloaded,
            stayOpen = downloading
        ) {
            if (downloaded) {
                Downloads.remove(this, t)
                Toast.makeText(this, "Download removed", Toast.LENGTH_SHORT).show()
                refreshPlaybackUi()
            } else {
                downloadCurrent()
            }
        }
        rows += NpMenuRow(iconRes = R.drawable.ic_share, text = "Share") { shareTrack(t) }
        rows += NpMenuRow(header = "PLAYBACK")
        rows += NpMenuRow(
            iconRes = R.drawable.ic_shuffle,
            text = "Shuffle",
            value = if (shuffleOn) "On" else "Off",
            accentIcon = shuffleOn,
            stayOpen = true
        ) { toggleShuffle() }
        rows += NpMenuRow(
            iconRes = if (repeatMode == 2) R.drawable.ic_repeat_one else R.drawable.ic_repeat,
            text = "Repeat",
            value = when (repeatMode) {
                1 -> "All"
                2 -> "One"
                else -> "Off"
            },
            accentIcon = repeatMode > 0,
            stayOpen = true
        ) { toggleRepeat() }
        rows += NpMenuRow(iconRes = R.drawable.ic_queue, text = "View Queue") { showQueue() }
        rows += NpMenuRow(iconRes = R.drawable.ic_skip_next, text = "Play Next") {
            playNextInsert(t)
        }
        rows += NpMenuRow(iconRes = R.drawable.ic_library, text = "Add to Queue") {
            appendToQueue(t)
        }
        rows += NpMenuRow(
            iconRes = R.drawable.ic_sleep,
            text = "Sleep Timer",
            value = sleepValue,
            accentIcon = sleepArmed
        ) { showSleepMenu() }
        rows += NpMenuRow(iconRes = R.drawable.ic_equalizer, text = "Equalizer") {
            showEqualizerSheet()
        }
        rows += NpMenuRow(header = "LYRICS")
        rows += NpMenuRow(iconRes = R.drawable.ic_lyrics, text = "Lyrics") { showLyrics() }
        rows += NpMenuRow(
            iconRes = R.drawable.ic_wave,
            text = "Lyric Sync",
            value = fmtOffset(LyricOffsets.effectiveMs(this, t))
        ) { showLyricOffsetMenu(t) }
        rows += NpMenuRow(header = "MORE")
        if (t.artistId != null) {
            rows += NpMenuRow(iconRes = R.drawable.ic_search, text = "Go to Artist") {
                hideNowPlaying()
                showArtist(t.artistId, t.artist, t.artworkLarge)
            }
        }
        rows += NpMenuRow(iconRes = R.drawable.ic_radio, text = "Start Radio") {
            startRadioFor(t)
        }
        rows += NpMenuRow(iconRes = R.drawable.ic_ambient, text = "Hide This Song") {
            Presence.hide(this, "song", current)
            Toast.makeText(this, "This song is hidden from presence", Toast.LENGTH_SHORT).show()
        }
        rows += NpMenuRow(
            iconRes = R.drawable.ic_glass,
            text = "Private Session",
            value = if (Presence.privateSession) "On" else "Off",
            accentIcon = Presence.privateSession,
            stayOpen = true
        ) {
            if (Presence.privateSession) {
                Presence.unhide(this)
                if (isPlayingSafe()) current?.let { Presence.post(this, "playing", it) }
                Toast.makeText(this, "Private session off", Toast.LENGTH_SHORT).show()
            } else {
                Presence.hide(this, "session", current)
                Toast.makeText(this, "Private session on. Nothing is shared.", Toast.LENGTH_SHORT)
                    .show()
            }
        }
        menuList.removeAllViews()
        var heightDp = 0
        rows.forEach { row ->
            if (row.header != null) {
                heightDp += 36
                menuList.addView(label(row.header, 11f, white50, semiboldTf).apply {
                    letterSpacing = 0.12f
                    setPadding(dp(14), dp(16), dp(14), dp(4))
                })
            } else {
                heightDp += 52
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    isClickable = true
                    rippleRect()
                    setOnClickListener {
                        if (row.stayOpen) {
                            row.action()
                            renderNpMenu(animate = false)
                        } else {
                            hideMenu()
                            row.action()
                        }
                    }
                }
                line.addView(
                    icon(row.iconRes, if (row.accentIcon) accent else white75),
                    LinearLayout.LayoutParams(dp(22), dp(22))
                )
                val text = label(row.text, 16f, Color.WHITE).apply {
                    setPadding(dp(14), 0, dp(8), 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                line.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                if (row.value != null) {
                    line.addView(label(row.value, 14f, if (row.accentIcon) accent else white55))
                }
                menuList.addView(line)
            }
        }
        fitMenuHeight(heightDp + 74, resetScroll = animate)
        menuOverlay.visibility = View.VISIBLE
        if (!animate) {
            menuOverlay.alpha = 1f
            menuPanel.translationY = 0f
            return
        }
        if (springsOff()) {
            menuOverlay.alpha = 1f
            menuPanel.translationY = 0f
            return
        }
        menuOverlay.alpha = 0f
        Springs.alpha(menuOverlay, 1f, 0.9f, 700f, instant = false)
        menuPanel.translationY = dp(28).toFloat()
        Springs.translationY(menuPanel, 0f, 0.82f, 620f, instant = false)
    }

    private fun showNpMenu() {
        if (current == null) return
        renderNpMenu(animate = true)
    }

    /** The lyric sync offset submenu (0.6.14): ±0.1s fine
     *  shifts, ±0.5s coarse, and a reset — the exact controls
     *  that used to sit on the lyrics page itself. */
    private fun showLyricOffsetMenu(t: Track) {
        lyricsTrack = t
        val title = "Lyric sync · ${fmtOffset(LyricOffsets.effectiveMs(this, t))}"
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Shift earlier · −0.5s" to { adjustLyricOffset(-500L) }
        items += "Shift earlier · −0.1s" to { adjustLyricOffset(-100L) }
        items += "Shift later · +0.1s" to { adjustLyricOffset(100L) }
        items += "Shift later · +0.5s" to { adjustLyricOffset(500L) }
        items += "Reset offset" to {
            LyricOffsets.clearTrack(this, t)
            lyricsActiveLine = -2
            lyricsSweepChars = -1
            updateLyricsHighlight()
            npLyricIdx = -2
            updateNpLyricLine()
        }
        showMenu(title, items)
    }

    private fun showSleepMenu() {
        val now = System.currentTimeMillis()
        val title = when {
            sleepDeadline > now -> "Sleep timer · " + fmt((sleepDeadline - now).toInt()) + " left"
            sleepAfterTrack -> "Sleep timer · ends after this track"
            sleepAfterQueue -> "Sleep timer · ends at the end of the queue"
            else -> "Sleep Timer"
        }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        for (m in listOf(10, 20, 30, 45, 60)) {
            items += (if (m == 60) "1 hour" else "$m minutes") to { setSleepTimer(m) }
        }
        items += "Custom…" to { showCustomSleepDialog() }
        items += "End of track" to { setSleepEndOfTrack() }
        items += "End of queue" to { setSleepEndOfQueue() }
        if (sleepDeadline > now || sleepAfterTrack || sleepAfterQueue) {
            items += "Turn off timer" to { setSleepTimer(0) }
        }
        showMenu(title, items)
    }

    private fun setSleepEndOfQueue() {
        cancelTimedSleep()
        sleepAfterTrack = false
        sleepAfterQueue = true
        updateSleepLabel()
        Toast.makeText(this, "Your sleep timer is set.", Toast.LENGTH_SHORT).show()
    }

    /** Custom sleep duration via a plain numeric input dialog. */
    private fun showCustomSleepDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "Minutes"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Sleep timer — custom")
            .setView(input)
            .setPositiveButton("Set") { _, _ ->
                val mins = input.text?.toString()?.trim()?.toIntOrNull()
                if (mins != null && mins > 0) {
                    setSleepTimer(mins)
                } else {
                    Toast.makeText(this, "Enter a number of minutes", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { glassifyDialog(it) }
    }

    private fun setSleepTimer(minutes: Int) {
        // Any previous timer — armed or mid-fade — is fully
        // cancelled first (callbacks, ramp, volume), so a change
        // of mind never leaves the player quiet or a stale
        // deadline armed.
        cancelTimedSleep()
        sleepAfterTrack = false
        sleepAfterQueue = false
        if (minutes <= 0) {
            Toast.makeText(this, "Sleep timer off", Toast.LENGTH_SHORT).show()
        } else {
            val totalMs = minutes * 60_000L
            sleepDeadline = System.currentTimeMillis() + totalMs
            // The ramp occupies the last 30 seconds — or the
            // whole timer, for a custom duration shorter than
            // the ramp itself.
            sleepFadeWindowMs = minOf(SLEEP_FADE_MS, totalMs)
            handler.postDelayed(sleepFadeStart, totalMs - sleepFadeWindowMs)
            // The single confirmation (spec §6); Android Toast stands
            // in for Spotify's white snackbar.
            Toast.makeText(this, "Your sleep timer is set.", Toast.LENGTH_SHORT).show()
        }
        updateSleepLabel()
    }

    private fun setSleepEndOfTrack() {
        cancelTimedSleep()
        sleepAfterQueue = false
        sleepAfterTrack = true
        updateSleepLabel()
        Toast.makeText(this, "Your sleep timer is set.", Toast.LENGTH_SHORT).show()
    }

    // ---- 0.6.8: timed sleep fade ----
    // A timed sleep timer no longer hard-cuts at the deadline
    // (the pre-0.6.8 path fired a ~2s fade AT expiry). The last
    // 30 seconds are the fade: [sleepFadeStart] fires one ramp
    // length before the deadline and [sleepFadeTick] re-derives
    // the volume from the remaining time on every pass, so the
    // ramp is a function of the deadline, not of any one player
    // instance — a track change mid-fade swaps in a fresh player
    // and the tick pulls it back onto the ramp within 150ms
    // (startPlaybackInternal also seeds it at the ramp value).
    // At zero the player pauses and volume returns to unity:
    // the next play, whenever it comes, starts full.

    private val sleepFadeStart = Runnable { beginSleepFade() }

    private val sleepFadeTick = object : Runnable {
        override fun run() {
            if (!sleepFadeRunning) return
            if (sleepDeadline - System.currentTimeMillis() <= 0L) {
                finishSleepTimer()
                return
            }
            player?.setVolume(sleepFadeVolumeNow())
            // Defensive only: a crossfade partner cannot exist
            // in the fade window (beginSleepFade settled any
            // running one and beginCrossfade is guarded), but a
            // silent partner beats a surprise one.
            outPlayer?.setVolume(0f)
            handler.postDelayed(this, 150)
        }
    }

    /** The ramp value for *right now*: 1 at the top of the fade
     *  window, 0 at the deadline. */
    private fun sleepFadeVolumeNow(): Float {
        if (sleepFadeWindowMs <= 0L) return 1f
        val remaining = sleepDeadline - System.currentTimeMillis()
        return (remaining.toFloat() / sleepFadeWindowMs).coerceIn(0f, 1f)
    }

    private fun beginSleepFade() {
        if (sleepDeadline <= 0L || sleepFadeRunning) return
        sleepFadeRunning = true
        // Sleep wins over every transition: a crossfade in
        // flight settles now, an armed gapless prep is
        // discarded, and neither re-arms while the fade runs
        // (both read sleepFadeRunning in their guards).
        if (outPlayer != null) finishCrossfadeNow()
        discardGaplessPrep()
        handler.post(sleepFadeTick)
    }

    /** The deadline itself: pause, restore unity volume, clear
     *  the timer. Volume is restored NOW, on the paused player,
     *  so no later play can ever inherit the bottom of the ramp. */
    private fun finishSleepTimer() {
        handler.removeCallbacks(sleepFadeTick)
        sleepFadeRunning = false
        sleepDeadline = 0L
        sleepFadeWindowMs = 0L
        gaplessFire?.let { handler.removeCallbacks(it) }
        gaplessFire = null
        val p = player
        if (p != null && p.isPlaying) p.pause()
        p?.setVolume(1f)
        updateSleepLabel()
        refreshPlaybackUi()
        Toast.makeText(this, "Sleep timer ended", Toast.LENGTH_SHORT).show()
    }

    /** Cancels the TIMED sleep timer wherever it stands — armed
     *  or mid-fade: callbacks removed, ramp abandoned, volume
     *  back to unity. Called by every timer-mode change, by the
     *  manual-pause path and by the conclusive stop. The
     *  end-of-track / end-of-queue modes are boundary modes, not
     *  this timer, and are not touched here. */
    private fun cancelTimedSleep() {
        handler.removeCallbacks(sleepFadeStart)
        handler.removeCallbacks(sleepFadeTick)
        // The expiry fade-out is a sleep callback too (0.6.13):
        // cancelling the timer abandons a mid-flight ramp.
        sleepFadeOut?.let { handler.removeCallbacks(it) }
        sleepFadeOut = null
        val wasFading = sleepFadeRunning
        sleepFadeRunning = false
        sleepDeadline = 0L
        sleepFadeWindowMs = 0L
        if (wasFading) player?.setVolume(1f)
        updateSleepLabel()
    }

    /** Sleep-timer expiry fades the volume out over ~2s, then pauses
     *  (spec §6), instead of hard-cutting. A crossfade's outgoing
     *  player is silenced and released too — sleep wins over fade. */
    private fun fadeOutAndPause() {
        // The boundary timer must never fire mid-fade (0.6.3,
        // WS-C): the player is still AUDIBLE for the ~2s fade,
        // and an armed prep swapping in would land at full
        // volume against the sleep timer's whole point.
        discardGaplessPrep()
        val p = player ?: return
        val out = outPlayer
        if (out != null) {
            handler.removeCallbacks(crossfadeTick)
            out.release()
            outPlayer = null
            p.setVolume(1f)
        }
        if (!p.isPlaying) return
        var step = 0
        val fade = object : Runnable {
            override fun run() {
                step++
                val v = (1f - step / 20f).coerceAtLeast(0f)
                p.setVolume(v)
                if (step < 20) {
                    handler.postDelayed(this, 100)
                } else {
                    sleepFadeOut = null
                    p.pause()
                    p.setVolume(1f)
                    refreshPlaybackUi()
                }
            }
        }
        // 0.6.13 audit fix: the fade lives in a FIELD now — as
        // an anonymous local it could never be cancelled, so a
        // destroyed activity's fade kept posting into its dead
        // handler and a sleep-cancel left the ramp running
        // underneath the restored volume.
        sleepFadeOut?.let { handler.removeCallbacks(it) }
        sleepFadeOut = fade
        handler.post(fade)
    }

    /** The honest remaining-time label under the Now Playing controls. */
    private fun updateSleepLabel() {
        if (!::npSleepLabel.isInitialized) return
        // Runs from the 500ms ticker: only touch the view when the
        // rendered string actually changes (jank pass).
        val text = when {
            sleepAfterTrack -> "Sleep timer · ends after this track"
            sleepAfterQueue -> "Sleep timer · ends at the end of the queue"
            sleepDeadline > 0 && sleepDeadline - System.currentTimeMillis() > 0 ->
                "Sleep timer · " + fmt((sleepDeadline - System.currentTimeMillis()).toInt())
            else -> ""
        }
        if (text == lastSleepLabel) return
        lastSleepLabel = text
        refreshTransportStates()
        if (text.isEmpty()) {
            npSleepLabel.visibility = View.GONE
        } else {
            npSleepLabel.text = text
            npSleepLabel.visibility = View.VISIBLE
        }
    }

    /** Context menu for any track row (⋯ button or long-press), on
     *  every screen that lists songs. */
    private fun showTrackMenu(track: Track) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Play Next" to { playNextInsert(track) }
        items += "Add to Queue" to { appendToQueue(track) }
        items += "Add to Playlist" to { showAddToPlaylist(track) }
        if (Downloads.isDownloaded(this, track)) {
            items += "Remove Download" to {
                Downloads.remove(this, track)
                Toast.makeText(this, "Download removed", Toast.LENGTH_SHORT).show()
                refreshPlaybackUi()
            }
        } else if (track.source != SOURCE_LOCAL) {
            items += "Download" to { startDownload(track) }
        }
        if (track.artistId != null) {
            items += "Go to Artist" to {
                if (::nowPlaying.isInitialized && nowPlaying.visibility == View.VISIBLE) hideNowPlaying()
                showArtist(track.artistId, track.artist, track.artworkLarge)
            }
        }
        items += "Share" to { shareTrack(track) }
        if (track.source == SOURCE_YOUTUBE) {
            items += "Start Radio" to { startRadioFor(track) }
        }
        val header = if (track.artist.isNotEmpty()) "${track.title}\n${track.artist}" else track.title
        showMenu(header, items)
    }

    // ------------------------------------------------------------ playlists UI

    /** Playlist picker: every playlist plus "New Playlist…". */
    private fun showAddToPlaylist(track: Track) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        Playlists.all(this).forEach { p ->
            items += p.name to {
                if (Playlists.addTrack(this, p.id, track)) {
                    Toast.makeText(this, "Added to ${p.name}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Already in ${p.name}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        items += "New Playlist…" to {
            showNameDialog("New Playlist", "") { name ->
                val p = Playlists.create(this, name)
                Playlists.addTrack(this, p.id, track)
                Toast.makeText(this, "Added to ${p.name}", Toast.LENGTH_SHORT).show()
            }
        }
        showMenu("Add to Playlist", items)
    }

    /** One-text-field dialog (playlist create/rename). */
    private fun showNameDialog(title: String, initial: String, onSubmit: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            hint = "Playlist name"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            setSingleLine(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            if (initial.isNotEmpty()) setSelection(initial.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) onSubmit(name)
            }
            .setNegativeButton("Cancel", null)
            .show().also { glassifyDialog(it) }
    }

    /**
     * Library refresh after a playlist mutation (0.6.13 audit
     * fix, HIGH): a plain showLibrary() here RESTORED the
     * retained pre-change tree — the new playlist was invisible,
     * a deleted one resurrected, until a tab switch forced a
     * rebuild. The mutation path drops the retained tree, and
     * when Library is the visible tab it also clears
     * displayedRootTab first, so beginScreen's saveCurrentRoot
     * cannot re-save the stale LIVE tree under the Library key
     * on the way in.
     */
    private fun showImportPlaylistDialog() {
        val input = EditText(this).apply {
            hint = "Paste playlist link"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            setSingleLine(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Import playlist")
            .setMessage("Public playlists only. First 100 tracks.")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val link = input.text?.toString()?.trim().orEmpty()
                if (link.isNotEmpty()) runPlaylistImport(link)
            }
            .setNegativeButton("Cancel", null)
            .show().also { glassifyDialog(it) }
    }

    private fun runPlaylistImport(link: String) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val status = label("Fetching playlist…", 15f, Color.WHITE)
        status.setPadding(dp(24), dp(16), dp(24), dp(16))
        val progress = android.app.AlertDialog.Builder(this)
            .setTitle("Importing")
            .setView(status)
            .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show().also { glassifyDialog(it) }
        executor.execute {
            val result = try {
                PlaylistImport.import(this, link, { cancelled.get() }) { done, total, title ->
                    runOnUiThread { status.text = "Matching $done of $total\n$title" }
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                progress.dismiss()
                when {
                    result == null -> Toast.makeText(
                        this,
                        "Could not fetch that playlist. Check the link, it must be public.",
                        Toast.LENGTH_LONG
                    ).show()
                    result.cancelled -> Toast.makeText(
                        this, "Import cancelled", Toast.LENGTH_SHORT
                    ).show()
                    result.playlist == null -> Toast.makeText(
                        this, "No tracks matched", Toast.LENGTH_LONG
                    ).show()
                    else -> {
                        refreshLibraryAfterMutation()
                        val extra = if (result.unmatched.isEmpty()) "" else
                            ", ${result.unmatched.size} not found: " +
                                result.unmatched.take(3).joinToString { it.title }
                        Toast.makeText(
                            this,
                            "Imported ${result.matched} tracks$extra",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun refreshLibraryAfterMutation() {
        retainedRoots.remove("Library")
        if (displayedRootTab == "Library") {
            displayedRootTab = null
            showLibrary()
        }
    }

    private fun showLibrary() {
        navRoot("tab:library") { showLibrary() }
        if (restoreRoot("Library")) return
        visibleScreen = "Library"
        generation++
        beginScreen("Library", showAvatar = true)
        displayedRootTab = "Library"

        content.addView(sectionTitle("Playlists"))
        // Create-playlist, promoted (0.6.11): making a playlist
        // used to be a plain row UNDER the list (and a "New
        // Playlist…" line inside the add-to-playlist picker) —
        // users asked where the make-a-playlist option even was.
        // It is now a filled pill at the TOP of the section,
        // impossible to miss, and the empty-state copy points at
        // it as well as at the ⋯ menu route.
        val createBtn = pillButton("+ New Playlist", filled = true) {
            showNameDialog("New Playlist", "") { name ->
                Playlists.create(this, name)
                refreshLibraryAfterMutation()
            }
        }
        val createLp = LinearLayout.LayoutParams(dp(168), dp(48))
        val importBtn = pillButton("Import playlist", filled = false) {
            showImportPlaylistDialog()
        }
        val importLp = LinearLayout.LayoutParams(dp(168), dp(48))
        importLp.leftMargin = dp(10)
        val playlistActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        playlistActions.addView(createBtn, createLp)
        playlistActions.addView(importBtn, importLp)
        val actionsLp = LinearLayout.LayoutParams(-2, -2)
        actionsLp.topMargin = dp(4)
        actionsLp.bottomMargin = dp(12)
        content.addView(playlistActions, actionsLp)
        val pinIds = PlaylistPins.ids(this).toHashSet()
        val playlists = Playlists.all(this)
            .sortedByDescending { it.id in pinIds }
        if (playlists.isEmpty()) {
            content.addView(label("No playlists yet. Make one with the button above, or from any song's ⋯ menu.", 14.5f, white50))
        } else {
            playlists.forEachIndexed { i, p ->
                if (i > 0) content.addView(hairline())
                content.addView(playlistRow(p))
            }
        }

        content.addView(sectionTitle("Your Music"))
        val likedCount = Favorites.liked(this).size
        content.addView(settingsRow("Liked Songs", "$likedCount liked") { showLiked() })
        val histCount = PlayHistory.totalPlays(this)
        content.addView(settingsRow("Listening History", "$histCount plays recorded") { showHistory() })
        content.addView(settingsRow("Your Listening", "Top tracks, artists and time") { showStats() })

        content.addView(sectionTitle("On This Device"))
        val locals = LocalTracks.all(this)
        if (locals.isNotEmpty()) {
            val localMode = SortPrefs.get(this, "local", SortPrefs.RECENT)
            val list = sortTracksByMode(locals.reversed(), localMode)
            content.addView(sectionTitle("${list.size} imported"))
            content.addView(
                sortRowView(
                    "local",
                    listOf(
                        SortPrefs.RECENT to "Recently added",
                        SortPrefs.TITLE to "Title",
                        SortPrefs.ARTIST to "Artist",
                        SortPrefs.DURATION to "Duration"
                    ),
                    SortPrefs.RECENT
                ) {
                    retainedRoots.remove("Library")
                    showLibrary()
                }
            )
            // Chunked (0.6.3, S1); the Import row + format note
            // render in onDone so they stay BELOW the tracks.
            val gen = generation
            addRowsChunked(
                list, content,
                queueContext = list,
                alive = { gen == generation },
                onDone = { completed -> if (completed) addImportTail() }
            )
        } else {
            addImportTail()
        }
    }

    /** Library tail: the import action + format note. Split out
     *  (0.6.3) because with chunked local-track rows it must
     *  render after the last chunk, not before it. */
    private fun addImportTail() {
        content.addView(
            settingsRow("Import Music Files", "Links to files — nothing is copied") {
                launchImport()
            }
        )
        content.addView(
            label(
                "MP3, AAC/M4A, FLAC, WAV, OGG and other formats this device can decode. " +
                    "If a file is moved or deleted, it stops working here too.",
                13f, white50
            )
        )
    }

    // ------------------------------------------------------------ local file import

    /**
     * System document picker (multi-select audio). Files are LINKED,
     * never copied: the persisted read permission keeps the content
     * URI playable across restarts, and deleting the file in a file
     * manager removes it here too — the Library copy says so.
     */
    private fun launchImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "audio/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, reqImport)
        } catch (_: Exception) {
            Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------- v6.1: lifecycle hooks

    override fun onStart() {
        super.onStart()
        activityStopped = false
    }

    override fun onStop() {
        activityStopped = true
        super.onStop()
    }

    /** The bar animator never runs while the app is backgrounded:
     *  cancelled here, re-armed by the state pass on resume if
     *  playback is still going. (Background PLAYBACK itself is the
     *  service's business and is untouched.) */
    override fun onPause() {
        super.onPause()
        visualizerAnimator?.cancel()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLinkIntent(intent)
    }

    private fun handleLinkIntent(intent: Intent?) {
        if (intent == null) return
        val text = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        YoutubeSource.videoIdFromText(text)?.let { pendingLinkId = it }
    }

    private fun openLinkFromClipboard() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val id = clip?.let { YoutubeSource.videoIdFromText(it) }
        if (id == null) {
            Toast.makeText(this, "No YouTube link on the clipboard", Toast.LENGTH_SHORT).show()
        } else {
            openLinkVideo(id)
        }
    }

    private fun openLinkVideo(videoId: String) {
        pushNav("link:$videoId") { openLinkVideo(videoId) }
        visibleScreen = "Link"
        generation++
        val gen = generation
        beginScreen("YouTube Link", showAvatar = false)
        val loading = label("Opening link…", 15f, white50)
        content.addView(loading)
        fetchPool.execute {
            val track = try {
                YoutubeSource.trackFromId(videoId)
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (gen != generation) return@runOnUiThread
                content.removeView(loading)
                if (track == null) {
                    content.addView(sectionTitle("Couldn't open that link"))
                    content.addView(
                        label(
                            "The video may be private, age-restricted or unavailable. Check the link and try again.",
                            15f, white50
                        )
                    )
                    content.addView(pillButton("Retry", filled = true) { openLinkVideo(videoId) })
                } else {
                    LinkMedia.mark(this@MainActivity, videoId)
                    content.addView(statusLine("From a YouTube link · plays and downloads as audio"))
                    addRowsChunked(
                        listOf(track), content,
                        queueContext = listOf(track),
                        alive = { gen == generation }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ArtworkLoader.dataSaver = dataSaverOn()
        if (::content.isInitialized) updateVisualizerState()
        val linkId = pendingLinkId
        if (linkId != null && ::content.isInitialized) {
            pendingLinkId = null
            openLinkVideo(linkId)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 7718 (POST_NOTIFICATIONS) is the only permission request
        // left in the app: granted or not, playback continues
        // exactly as before, so there is nothing to do here. (The
        // old 7717 RECORD_AUDIO request died with the audiofx live
        // visualizer in 0.6.7.)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == reqProfilePhoto) {
            data.data?.let { onProfilePhotoPicked(it) }
            return
        }
        if (requestCode != reqImport) return
        val uris = ArrayList<android.net.Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        Toast.makeText(this, "Importing ${uris.size} file(s)…", Toast.LENGTH_SHORT).show()
        executor.execute {
            val imported = ArrayList<Track>()
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                    // Some providers grant non-persistable access; the
                    // track still imports for this session.
                }
                extractLocalTrack(uri)?.let { imported.add(it) }
            }
            val added = if (imported.isNotEmpty()) LocalTracks.addAll(this@MainActivity, imported) else 0
            runOnUiThread {
                when {
                    added > 0 -> Toast.makeText(
                        this@MainActivity, "Imported $added file(s)", Toast.LENGTH_SHORT
                    ).show()
                    imported.isNotEmpty() -> Toast.makeText(
                        this@MainActivity, "Already imported", Toast.LENGTH_SHORT
                    ).show()
                    else -> Toast.makeText(
                        this@MainActivity, "Couldn't read those files", Toast.LENGTH_LONG
                    ).show()
                }
                if (visibleScreen == "Library") showLibrary()
            }
        }
    }

    /** Reads title/artist/duration + embedded artwork via
     *  MediaMetadataRetriever; artwork is written once into
     *  filesDir/local_art and referenced as a file:// URL (the
     *  ArtworkLoader decodes file: URLs from disk). */
    private fun extractLocalTrack(uri: android.net.Uri): Track? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            var title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim().orEmpty()
            var artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim().orEmpty()
            // The file's own album tag (0.6.15): local tracks
            // group under it on Home's unified rail, same as
            // streamed tracks under their YTM album.
            val albumTag = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotEmpty() }
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (title.isEmpty()) {
                title = displayName(uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                    ?: "Unknown title"
            }
            if (artist.isEmpty()) artist = "Unknown artist"
            var artPath: String? = null
            val pic = mmr.embeddedPicture
            if (pic != null) {
                try {
                    val dir = java.io.File(filesDir, "local_art").apply { mkdirs() }
                    val f = java.io.File(
                        dir, Integer.toHexString(uri.toString().hashCode()) + ".jpg"
                    )
                    if (!f.exists()) f.writeBytes(pic)
                    artPath = android.net.Uri.fromFile(f).toString()
                } catch (_: Exception) {
                    artPath = null
                }
            }
            Track(
                uri.toString(), title, artist, (durMs / 1000).toInt(),
                artPath, artPath, SOURCE_LOCAL, null, albumTag, null
            )
        } catch (_: Exception) {
            null
        } finally {
            try {
                mmr.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun displayName(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    private fun playlistRow(p: Playlist): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            rippleRect()
            setOnClickListener { showPlaylist(p.id) }
            setOnLongClickListener {
                showPlaylistMenu(p)
                true
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 9)
        }
        val first = p.tracks.firstOrNull()
        ArtworkLoader.load(
            p.cover ?: first?.artworkSmall ?: first?.artworkLarge, img, null, dp(52)
        )
        row.addView(img, LinearLayout.LayoutParams(dp(52), dp(52)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(p.name, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val totalSec = p.tracks.sumOf { it.duration }
        val sub = buildString {
            if (PlaylistPins.isPinned(this@MainActivity, p.id)) append("Pinned · ")
            append("${p.tracks.size} tracks")
            if (totalSec > 0) append(" · ").append(fmt(totalSec * 1000))
        }
        text.addView(label(sub, 14.5f, white50))
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        val moreIcon = icon(R.drawable.ic_more, Color.argb(115, 255, 255, 255)).apply {
            setOnClickListener { showPlaylistMenu(p) }
        }
        row.addView(moreIcon, LinearLayout.LayoutParams(dp(28), dp(28)))
        return row
    }

    private fun showPlaylistMenu(p: Playlist) {
        showMenu(
            p.name, listOf(
                (if (PlaylistPins.isPinned(this, p.id)) "Unpin" else "Pin to top") to {
                    val nowPinned = PlaylistPins.toggle(this, p.id)
                    Toast.makeText(
                        this,
                        if (nowPinned) "Pinned to the top of your library" else "Unpinned",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (visibleScreen != "Playlist") refreshLibraryAfterMutation()
                },
                "Set cover…" to { showCoverPicker(p) },
                "Play" to {
                    if (p.tracks.isNotEmpty()) {
                        setQueue(p.tracks)
                        play(p.tracks.first())
                    }
                },
                "Download All" to {
                    downloadAllTracks(p.tracks, p.name)
                },
                "Rename" to {
                    showNameDialog("Rename Playlist", p.name) { name ->
                        Playlists.rename(this, p.id, name)
                        // 0.6.13: refresh whichever surface shows
                        // the name — the Library list (mutation
                        // path, never the retained tree) or the
                        // playlist page itself, whose header used
                        // to keep the old name until re-entry.
                        if (visibleScreen == "Playlist") {
                            retainedRoots.remove("Library")
                            showPlaylist(p.id)
                        } else {
                            refreshLibraryAfterMutation()
                        }
                    }
                },
                "Delete Playlist" to {
                    showMenu(
                        "Delete “${p.name}”?", listOf(
                            "Delete" to {
                                Playlists.delete(this, p.id)
                                Toast.makeText(this, "Playlist deleted", Toast.LENGTH_SHORT).show()
                                refreshLibraryAfterMutation()
                            },
                            "Cancel" to {}
                        )
                    )
                }
            )
        )
    }

    private fun showCoverPicker(p: Playlist) {
        val arts = p.tracks
            .mapNotNull { t -> (t.artworkLarge ?: t.artworkSmall)?.let { t to it } }
            .distinctBy { it.second }
            .take(8)
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Auto (artwork mosaic)" to { setPlaylistCover(p, null) }
        arts.forEach { (t, url) ->
            items += t.title to { setPlaylistCover(p, url) }
        }
        showMenu("Playlist cover", items)
    }

    private fun setPlaylistCover(p: Playlist, cover: String?) {
        Playlists.setCover(this, p.id, cover)
        if (visibleScreen == "Playlist") {
            showPlaylist(p.id)
        } else {
            refreshLibraryAfterMutation()
        }
    }

    private fun showPlaylist(playlistId: String) {
        pushNav("playlist:$playlistId") { showPlaylist(playlistId) }
        visibleScreen = "Playlist"
        generation++
        val p = Playlists.get(this, playlistId) ?: run {
            showLibrary()
            return
        }
        beginScreen(p.name, showAvatar = false)
        val sortMode = SortPrefs.get(this, "playlist", SortPrefs.ORDER)
        val indexed = p.tracks.withIndex().toList()
        val displayIndexed = when (sortMode) {
            SortPrefs.RECENT -> indexed.reversed()
            SortPrefs.TITLE -> indexed.sortedWith(
                compareBy<IndexedValue<Track>> { it.value.title.lowercase() }
            )
            SortPrefs.ARTIST -> indexed.sortedWith(
                compareBy<IndexedValue<Track>> { it.value.artist.lowercase() }
                    .thenBy { it.value.title.lowercase() }
            )
            SortPrefs.DURATION -> indexed.sortedBy { it.value.duration }
            else -> indexed
        }
        val displayTracks = displayIndexed.map { it.value }
        // 0.6.13 PLAYLIST REDESIGN (inspo: the iOS 27 beta page
        // Arz supplied): a tall artwork banner whose image melts
        // into the page through a shade gradient, the title set
        // INTO the fade, and a centered row of circular actions
        // (shuffle · BIG white play disc · download · more)
        // replacing the old centered-square-art + pill layout.
        // Playlists have no single cover, so the banner art is a
        // 2x2 mosaic of the first four tracks (a lone track just
        // fills the frame; an empty playlist gets a tinted
        // placeholder with the note glyph).
        val banner = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(tintWithAccent(Color.rgb(24, 24, 24), 0.30f))
                cornerRadius = dp(18).toFloat()
            }
            clipToOutline = true
        }
        val bannerLp = LinearLayout.LayoutParams(-1, dp(264))
        bannerLp.topMargin = dp(8)
        banner.layoutParams = bannerLp
        val mosaicTracks = p.tracks.take(4)
        if (p.cover != null) {
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            ArtworkLoader.load(
                p.cover, img, null, resources.displayMetrics.widthPixels
            )
            banner.addView(img, FrameLayout.LayoutParams(-1, -1))
        } else if (mosaicTracks.isEmpty()) {
            banner.addView(
                icon(R.drawable.ic_library, white50).apply {
                    setPadding(dp(30), dp(30), dp(30), dp(30))
                },
                FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER)
            )
        } else if (mosaicTracks.size == 1) {
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            // Explicit decode target (optimization pass): the
            // no-target load falls back to a 512px guess before
            // layout; the banner is screen-wide, so say so.
            ArtworkLoader.load(
                mosaicTracks[0].artworkLarge ?: mosaicTracks[0].artworkSmall,
                img, mosaicTracks[0].artworkSmall, resources.displayMetrics.widthPixels
            )
            banner.addView(img, FrameLayout.LayoutParams(-1, -1))
        } else {
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val cellPx = resources.displayMetrics.widthPixels / 2
            for (r in 0 until 2) {
                val rowL = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (col in 0 until 2) {
                    val t = mosaicTracks[(r * 2 + col) % mosaicTracks.size]
                    val cell = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                    // Each cell shows at half screen width; decode
                    // to that bucket (256) instead of the 512
                    // fallback — 4 cells, ~4x less decode work.
                    ArtworkLoader.load(t.artworkLarge ?: t.artworkSmall, cell, t.artworkSmall, cellPx)
                    rowL.addView(cell, LinearLayout.LayoutParams(0, -1, 1f))
                }
                grid.addView(rowL, LinearLayout.LayoutParams(-1, 0, 1f))
            }
            banner.addView(grid, FrameLayout.LayoutParams(-1, -1))
        }
        // The melt: transparent at the top, the page background
        // by the bottom, so art and page are one surface.
        banner.addView(
            View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.argb(90, Color.red(bgColor), Color.green(bgColor), Color.blue(bgColor)),
                        bgColor
                    )
                )
            },
            FrameLayout.LayoutParams(-1, -1)
        )
        val totalSec = p.tracks.sumOf { it.duration }
        val bannerLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), 0, dp(18), dp(14))
        }
        bannerLabels.addView(label(p.name, 25f, Color.WHITE, boldTf).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        bannerLabels.addView(
            label(
                buildString {
                    append("${p.tracks.size} tracks")
                    if (totalSec > 0) append(" · ").append(fmt(totalSec * 1000))
                },
                13f, white75
            ).apply { gravity = Gravity.CENTER }
        )
        banner.addView(bannerLabels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        content.addView(banner)
        if (p.tracks.isNotEmpty()) {
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val aLp = LinearLayout.LayoutParams(-1, -2)
            aLp.topMargin = dp(14)
            aLp.bottomMargin = dp(8)
            actions.layoutParams = aLp
            val shuffleBtn = icon(R.drawable.ic_shuffle, Color.WHITE).apply {
                background = solidBg(999f, surface2)
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = "Shuffle play"
                setOnClickListener {
                    shuffleOn = true
                    setPlayContext("Playlist", p.name)
                    setQueue(displayTracks)
                    mixPlaylistId = p.id
                    refreshTransportStates()
                    play(displayTracks[playOrder.firstOrNull() ?: 0])
                }
            }
            actions.addView(shuffleBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
            // The BIG white play disc (the inspo's centerpiece;
            // same disc language as Now Playing's play button).
            val playDisc = ImageView(this).apply {
                setImageResource(R.drawable.ic_play)
                setColorFilter(Color.BLACK)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    shape = GradientDrawable.OVAL
                }
                setPadding(dp(20), dp(20), dp(20), dp(20))
                isClickable = true
                isFocusable = true
                contentDescription = "Play"
                setOnClickListener {
                    setPlayContext("Playlist", p.name)
                    setQueue(displayTracks)
                    mixPlaylistId = p.id
                    play(displayTracks.first())
                }
            }
            MotionPress.attach(playDisc, primary = true) { springsOff() }
            val playLp = LinearLayout.LayoutParams(dp(64), dp(64))
            playLp.setMargins(dp(18), 0, dp(18), 0)
            actions.addView(playDisc, playLp)
            // Download-all (0.6.11): downloaded state shows the
            // accent check version.
            val plDlKeys = Downloads.downloadedKeys(this)
            val plAllDown = p.tracks.all {
                it.source == SOURCE_LOCAL || Downloads.key(it) in plDlKeys
            }
            val plDlBtn = icon(
                if (plAllDown) R.drawable.ic_downloaded else R.drawable.ic_download,
                if (plAllDown) accent else Color.WHITE
            ).apply {
                background = solidBg(999f, surface2)
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = "Download all"
                setOnClickListener { downloadAllTracks(displayTracks, p.name) }
            }
            val dlLp = LinearLayout.LayoutParams(dp(44), dp(44))
            dlLp.marginEnd = dp(14)
            actions.addView(plDlBtn, dlLp)
            val menuBtn = icon(R.drawable.ic_more, Color.WHITE).apply {
                background = solidBg(999f, surface2)
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = "Playlist options"
                setOnClickListener { showPlaylistMenu(p) }
            }
            actions.addView(menuBtn, LinearLayout.LayoutParams(dp(44), dp(44)))
            content.addView(actions)
            // Mix bar (0.6.19): the toggle that turns this page
            // into the transition editor. Accent-filled while on.
            val mixOn = mixModePlaylistId == p.id
            val mixBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val mixLp = LinearLayout.LayoutParams(-1, -2)
            mixLp.bottomMargin = dp(6)
            mixBar.layoutParams = mixLp
            val mixToggle = label(
                if (mixOn) "Mix · On" else "Mix", 14f,
                if (mixOn) Color.BLACK else Color.WHITE, semiboldTf
            ).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(18), dp(9), dp(18), dp(9))
                background = if (mixOn) {
                    GradientDrawable().apply {
                        setColor(accent)
                        cornerRadius = dp(999).toFloat()
                    }
                } else {
                    solidBg(999f, surface2)
                }
                setOnClickListener {
                    mixModePlaylistId = if (mixOn) null else p.id
                    if (!mixOn) {
                        // Entering Mix: queue honest analysis for
                        // every track whose audio is on the device
                        // and whose numbers we don't have yet.
                        queueMixAnalysis(p)
                    } else {
                        TrackAnalyzer.cancelRunning()
                    }
                    showPlaylist(p.id)
                }
            }
            mixBar.addView(mixToggle)
            content.addView(mixBar)
            if (mixOn) {
                addMixHeader(p)
                val gen = generation
                addMixRowsChunked(p, content, alive = { gen == generation })
            } else {
                // Rows with playlist-specific menus: reorder happens
                // through explicit Move Up / Move Down items (the list
                // UI has no drag framework; numbered moves are exact).
                // Chunked (0.6.3, S1): a 200-track playlist no longer
                // builds in one main-thread pass.
                content.addView(
                    sortRowView(
                        "playlist",
                        listOf(
                            SortPrefs.ORDER to "Playlist order",
                            SortPrefs.RECENT to "Recently added",
                            SortPrefs.TITLE to "Title",
                            SortPrefs.ARTIST to "Artist",
                            SortPrefs.DURATION to "Duration"
                        ),
                        SortPrefs.ORDER
                    ) { showPlaylist(p.id) }
                )
                val gen = generation
                addRowsChunked(
                    displayTracks, content,
                    queueContext = displayTracks,
                    contextLabel = "Playlist" to p.name,
                    menuOverrideFor = { i ->
                        {
                            showPlaylistTrackMenu(
                                p.id, displayTracks[i], displayIndexed[i].index,
                                sorted = sortMode != SortPrefs.ORDER
                            )
                        }
                    },
                    alive = { gen == generation },
                    playHook = { mixPlaylistId = p.id }
                )
            }
        } else {
            content.addView(label("This playlist is empty.", 15f, white50).apply {
                setPadding(0, dp(18), 0, 0)
            })
            content.addView(label("Add tracks from any song's ⋯ menu → Add to Playlist.", 14f, white50))
        }
    }

    private fun showPlaylistTrackMenu(playlistId: String, track: Track, index: Int, sorted: Boolean = false) {
        val p = Playlists.get(this, playlistId) ?: return
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += "Play Next" to { playNextInsert(track) }
        items += "Add to Queue" to { appendToQueue(track) }
        if (!sorted && index > 0) {
            items += "Move Up" to {
                Playlists.moveTrack(this, playlistId, index, index - 1)
                showPlaylist(playlistId)
            }
        }
        if (!sorted && index < p.tracks.size - 1) {
            items += "Move Down" to {
                Playlists.moveTrack(this, playlistId, index, index + 1)
                showPlaylist(playlistId)
            }
        }
        if (Downloads.isDownloaded(this, track)) {
            items += "Remove Download" to {
                Downloads.remove(this, track)
                Toast.makeText(this, "Download removed", Toast.LENGTH_SHORT).show()
                refreshPlaybackUi()
            }
        } else if (track.source != SOURCE_LOCAL) {
            items += "Download" to { startDownload(track) }
        }
        items += "Remove from Playlist" to {
            Playlists.removeTrackAt(this, playlistId, index)
            Toast.makeText(this, "Removed from ${p.name}", Toast.LENGTH_SHORT).show()
            showPlaylist(playlistId)
        }
        items += "Share" to { shareTrack(track) }
        val header = if (track.artist.isNotEmpty()) "${track.title}\n${track.artist}" else track.title
        showMenu(header, items)
    }

    // ------------------------------------------------------------ Mix UI (0.6.19)

    /** Entering Mix mode: queue analysis for every track whose
     *  audio is on the device and whose numbers are missing.
     *  The analyzer runs them one at a time in the background;
     *  rows update in place as each lands ([onAnalysisDone]). */
    private fun queueMixAnalysis(p: Playlist) {
        for (t in p.tracks) {
            if (AnalysisStore.get(this, t) == null) {
                TrackAnalyzer.enqueue(this, t)
            }
        }
    }

    /** An analysis finished (or failed): update its visible Mix
     *  row in place. Failure restores the Analyze affordance —
     *  the numbers are never faked, so a failed read simply
     *  leaves the row at "--" with the button back. */
    private fun onAnalysisDone(key: String) {
        if (isFinishing || isDestroyed) return
        val (meta, analyzeBtn) = mixRowMeta[key] ?: return
        val a = AnalysisStore.all(this)[key]
        if (a != null) {
            meta.text = a.summary()
            analyzeBtn?.visibility = View.GONE
        } else {
            meta.text = "-- BPM · --"
            analyzeBtn?.let {
                it.text = "Analyze"
                it.isEnabled = true
                it.visibility = View.VISIBLE
            }
        }
    }

    private fun mixMetaText(track: Track): String {
        val a = AnalysisStore.get(this, track)
        if (a != null) return a.summary()
        if (TrackAnalyzer.isAnalyzing(track)) return "Analyzing…"
        return "-- BPM · --"
    }

    /** Mix mode header: reorder controls + the honest explainer
     *  of where the numbers come from. */
    private fun addMixHeader(p: Playlist) {
        val known = p.tracks.count { AnalysisStore.get(this, it) != null }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val reorderBtn = label("Smart Reorder", 13.5f, Color.WHITE, mediumTf).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = solidBg(999f, surface2)
            setOnClickListener { applySmartReorder(p) }
        }
        row.addView(reorderBtn)
        val undo = mixUndo
        if (undo != null && undo.first == p.id) {
            val undoBtn = label("Undo Reorder", 13.5f, accent, mediumTf).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    Playlists.setTracks(this@MainActivity, p.id, undo.second)
                    mixUndo = null
                    Toast.makeText(this@MainActivity, "Original order restored", Toast.LENGTH_SHORT).show()
                    showPlaylist(p.id)
                }
            }
            val uLp = LinearLayout.LayoutParams(-2, -2)
            uLp.marginStart = dp(10)
            row.addView(undoBtn, uLp)
        }
        row.addView(
            label("$known of ${p.tracks.size} analyzed", 12.5f, white50),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) }
        )
        content.addView(row)
        content.addView(
            label(
                "BPM and key are read from each song's audio, on this phone. " +
                    "Songs that are not downloaded yet show -- and join in once downloaded.",
                12.5f, white50
            ).apply { setPadding(0, dp(2), 0, dp(8)) }
        )
    }

    private fun applySmartReorder(p: Playlist) {
        val knownCount = p.tracks.count { AnalysisStore.get(this, it) != null }
        if (knownCount < 2) {
            Toast.makeText(
                this,
                "Not enough analyzed songs yet. Download songs and Mix will read their BPM and key.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val newOrder = SmartReorder.reorder(p.tracks, AnalysisStore.all(this))
        if (newOrder == p.tracks) {
            Toast.makeText(this, "This order already flows smoothly.", Toast.LENGTH_SHORT).show()
            return
        }
        // The old order is kept for one-tap Undo — a reorder
        // must never silently destroy the user's arrangement.
        mixUndo = p.id to p.tracks
        Playlists.setTracks(this, p.id, newOrder)
        retainedRoots.remove("Library")
        Toast.makeText(this, "Reordered for smoother transitions", Toast.LENGTH_SHORT).show()
        showPlaylist(p.id)
    }

    /** Chunked Mix row builder: track rows and the transition
     *  chips between them, built in slices like [addRowsChunked]
     *  so a 200-track playlist never janks the page open. */
    private fun addMixRowsChunked(p: Playlist, target: LinearLayout, alive: () -> Boolean) {
        val tracks = p.tracks
        if (tracks.isEmpty()) return
        mixRowMeta.clear()
        chunkBuildsInFlight++
        var idx = 0
        fun step() {
            if (isFinishing || isDestroyed || !alive()) {
                chunkBuildsInFlight--
                return
            }
            val end = minOf(idx + 20, tracks.size)
            while (idx < end) {
                addMixTrackRow(p, tracks[idx], idx, target)
                if (idx < tracks.lastIndex) {
                    addTransitionChip(p, tracks[idx], tracks[idx + 1], target)
                }
                idx++
            }
            if (idx < tracks.size) {
                handler.post { step() }
            } else {
                chunkBuildsInFlight--
            }
        }
        step()
    }

    private fun addMixTrackRow(p: Playlist, track: Track, index: Int, target: LinearLayout) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            rippleRect()
            setOnClickListener {
                setQueue(p.tracks)
                setPlayContext("Playlist", p.name)
                mixPlaylistId = p.id
                play(track)
            }
            setOnLongClickListener {
                showPlaylistTrackMenu(p.id, track, index)
                true
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 7)
        }
        ArtworkLoader.load(track.artworkSmall ?: track.artworkLarge, img, null, dp(48))
        row.addView(img, LinearLayout.LayoutParams(dp(48), dp(48)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(track.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        text.addView(label(track.artist, 14.5f, white50).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        // The Mix column: real numbers or an honest placeholder,
        // plus the Analyze affordance when the audio is here.
        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        val meta = label(mixMetaText(track), 12.5f, white55, mediumTf).apply {
            gravity = Gravity.END
            isSingleLine = true
        }
        metaCol.addView(meta)
        var analyzeBtn: TextView? = null
        val hasAnalysis = AnalysisStore.get(this, track) != null
        if (!hasAnalysis && analysisSourceFor(this, track) != null) {
            val btn = label(
                if (TrackAnalyzer.isAnalyzing(track)) "Working…" else "Analyze",
                12.5f, accent, semiboldTf
            ).apply {
                gravity = Gravity.END
                isSingleLine = true
                setPadding(dp(6), dp(4), 0, 0)
                isEnabled = !TrackAnalyzer.isAnalyzing(track)
            }
            btn.setOnClickListener {
                if (TrackAnalyzer.enqueue(this@MainActivity, track)) {
                    meta.text = "Analyzing…"
                    btn.text = "Working…"
                    btn.isEnabled = false
                }
            }
            analyzeBtn = btn
            metaCol.addView(analyzeBtn)
        }
        row.addView(metaCol)
        mixRowMeta[trackKey(track)] = meta to analyzeBtn
        val moreIcon = icon(R.drawable.ic_more, Color.argb(115, 255, 255, 255)).apply {
            setOnClickListener { showPlaylistTrackMenu(p.id, track, index) }
        }
        val mLp = LinearLayout.LayoutParams(dp(28), dp(28))
        mLp.marginStart = dp(6)
        row.addView(moreIcon, mLp)
        target.addView(row)
    }

    /** The tappable transition chip between two tracks: "Auto"
     *  in dim type, or the custom's summary in the accent. */
    private fun addTransitionChip(p: Playlist, out: Track, incoming: Track, target: LinearLayout) {
        val t = MixStore.get(this, p.id, out, incoming)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(1), 0, dp(1))
        }
        val chip = label(
            if (t == null) "· · ·  Auto transition  · · ·" else "— ${t.summary()} —",
            12.5f, if (t == null) white50 else accent, semiboldTf
        ).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(14), dp(6), dp(14), dp(6))
            if (t != null) background = solidBg(999f, surface2)
            setOnClickListener { showMixTransitionEditor(p, out, incoming) }
        }
        wrap.addView(chip)
        target.addView(wrap)
    }

    /** The per-pair editor sheet (the app's AlertDialog idiom,
     *  like Crossfade): style chips + three sliders. Saving Auto
     *  deletes the custom entry; the pair falls back to the
     *  global crossfade, and the sheet says so. */
    private fun showMixTransitionEditor(p: Playlist, out: Track, incoming: Track) {
        val existing = MixStore.get(this, p.id, out, incoming)
        var style: MixStyle? = existing?.style
        var length = existing?.lengthSec ?: crossfadeSec().takeIf { it > 0 } ?: 8
        var outSkip = existing?.outSkipSec ?: 0
        var inSkip = existing?.inSkipSec ?: 0

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        box.addView(label(out.title, 14.5f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        box.addView(label("into  ${incoming.title}", 14.5f, white55).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(6))
        })

        // Style chips (single-line, horizontally scrollable —
        // the EQ sheet's anti-crush pattern).
        val chips = HashMap<String, TextView>()
        var slidersEnabled: (Boolean) -> Unit = {}
        fun refreshChips() {
            for ((name, chip) in chips) {
                val selected = (name == "Auto" && style == null) ||
                    (style != null && name == style!!.label)
                chip.setTextColor(if (selected) Color.BLACK else white55)
                chip.background = if (selected) {
                    GradientDrawable().apply {
                        setColor(accent)
                        cornerRadius = dp(999).toFloat()
                    }
                } else {
                    solidBg(999f, surface2)
                }
            }
            slidersEnabled(style != null)
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
        }
        for (name in listOf("Auto", "Fade", "Rise", "Blend")) {
            val chip = label(name, 13.5f, white55, mediumTf).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(dp(13), dp(7), dp(13), dp(7))
                setOnClickListener {
                    style = if (name == "Auto") null else MixStyle.valueOf(name.uppercase())
                    refreshChips()
                }
            }
            val lp = LinearLayout.LayoutParams(-2, -2)
            lp.marginEnd = dp(8)
            chipRow.addView(chip, lp)
            chips[name] = chip
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        box.addView(chipScroll)

        // Sliders.
        val seekBars = ArrayList<SeekBar>()
        fun sliderRow(
            title: String,
            maxV: Int,
            initial: Int,
            format: (Int) -> String,
            onChange: (Int) -> Unit
        ): LinearLayout {
            val wrap = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, 0)
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            head.addView(label(title, 13.5f, white55, mediumTf), LinearLayout.LayoutParams(0, -2, 1f))
            val value = label(format(initial), 13.5f, Color.WHITE, mediumTf)
            head.addView(value)
            wrap.addView(head)
            val seek = SeekBar(this).apply {
                max = maxV
                progress = initial
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        value.text = format(progress)
                        onChange(progress)
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            seekBars += seek
            wrap.addView(seek)
            return wrap
        }
        box.addView(sliderRow("Transition length", 15, length - 1, { "${it + 1}s" }, { length = it + 1 }))
        box.addView(
            sliderRow(
                "End this song early", 15, outSkip,
                { if (it == 0) "Plays to the end" else "${it}s before the end" },
                { outSkip = it }
            )
        )
        box.addView(
            sliderRow(
                "Start the next song", 15, inSkip,
                { if (it == 0) "From the start" else "${it}s in" },
                { inSkip = it }
            )
        )
        box.addView(
            label(
                "Auto uses your global crossfade (${crossfadeSec()}s). " +
                    "A custom transition overlaps the two songs for real when this playlist plays.",
                12.5f, white50
            ).apply { setPadding(0, dp(12), 0, 0) }
        )
        slidersEnabled = { on ->
            seekBars.forEach {
                it.isEnabled = on
                it.alpha = if (on) 1f else 0.35f
            }
        }
        refreshChips()

        android.app.AlertDialog.Builder(this)
            .setTitle("Transition")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                val t = style?.let { MixTransition(it, length, outSkip, inSkip) }
                MixStore.set(this, p.id, out, incoming, t)
                showPlaylist(p.id)
            }
            .setNegativeButton("Cancel", null)
            .show().also { glassifyDialog(it) }
    }

    private fun showLiked() {
        pushNav("liked") { showLiked() }
        visibleScreen = "Liked"
        generation++
        beginScreen("Liked Songs", showAvatar = false)
        val liked = Favorites.liked(this)
        if (liked.isEmpty()) {
            content.addView(sectionTitle("Nothing liked yet"))
            content.addView(label("Tap the heart on Now Playing and the song lands here.", 15f, white50))
        } else {
            content.addView(sectionTitle("${liked.size} liked"))
            // Download-all for the collection (0.6.11), same
            // helper as the playlist and album pages.
            content.addView(
                settingsRow("Download All", "Save every liked song for offline", iconRes = R.drawable.ic_download) {
                    downloadAllTracks(liked, "Liked Songs")
                }
            )
            val likedMode = SortPrefs.get(this, "liked", SortPrefs.RECENT)
            val likedDisplay = sortTracksByMode(liked, likedMode)
            content.addView(
                sortRowView(
                    "liked",
                    listOf(
                        SortPrefs.RECENT to "Recently liked",
                        SortPrefs.TITLE to "Title",
                        SortPrefs.ARTIST to "Artist",
                        SortPrefs.DURATION to "Duration"
                    ),
                    SortPrefs.RECENT
                ) { showLiked() }
            )
            val gen = generation
            addRowsChunked(
                likedDisplay, content,
                queueContext = likedDisplay,
                contextLabel = "Playlist" to "Liked Songs",
                alive = { gen == generation }
            )
        }
    }

    private fun showHistory() {
        pushNav("history") { showHistory() }
        visibleScreen = "History"
        generation++
        beginScreen("Listening History", showAvatar = false)
        val events = PlayHistory.events(this)
        if (events.isEmpty()) {
            content.addView(sectionTitle("No plays yet"))
            content.addView(label("Everything you play is recorded here, on this device only.", 15f, white50))
        } else {
            content.addView(sectionTitle("${events.size} plays"))
            val list = events.map { it.first }
            val gen = generation
            addRowsChunked(list, content, queueContext = list, alive = { gen == generation })
        }
    }

    private fun showStats() {
        pushNav("stats") { showStats() }
        visibleScreen = "Stats"
        generation++
        beginScreen("Your Listening", showAvatar = false)
        val total = PlayHistory.totalPlays(this)
        val listened = PlayHistory.listenedMs(this)
        content.addView(sectionTitle("Overview"))
        content.addView(label("Total plays · $total", 16f, Color.WHITE))
        val mins = listened / 60_000
        val timeText = when {
            mins >= 60 -> "${mins / 60} h ${mins % 60} min"
            mins > 0 -> "$mins min"
            else -> "under a minute"
        }
        content.addView(label("Time listened · about $timeText", 16f, Color.WHITE))
        content.addView(
            label(
                "Time is measured from real playback on this device and rounded — treat it as an estimate.",
                12.5f, white50
            )
        )
        val topTracks = PlayHistory.topTracks(this, 10)
        if (topTracks.isNotEmpty()) {
            content.addView(sectionTitle("Top Tracks"))
            val ctx = topTracks.map { it.first }
            topTracks.forEachIndexed { i, (t, count) ->
                if (i > 0) content.addView(hairline())
                addTrackRow(t, content, ctx)
                // Play count appended as a trailing label row is
                // overkill; the count rides in the stats line below
                // via a dedicated compact row instead.
            }
            content.addView(statusLine(topTracks.joinToString(" · ") { "${it.first.title} ×${it.second}" }))
        }
        val topArtists = PlayHistory.topArtists(this, 10)
        if (topArtists.isNotEmpty()) {
            content.addView(sectionTitle("Top Artists"))
            topArtists.forEach { (name, count, rep) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(10), 0, dp(10))
                    if (rep?.artistId != null) {
                        rippleRect()
                        setOnClickListener { showArtist(rep.artistId, name, rep.artworkLarge) }
                    }
                }
                val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                text.addView(label(name, 16f, Color.WHITE, mediumTf))
                text.addView(label("$count plays", 14f, white50))
                row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                content.addView(row)
            }
        }
        if (topTracks.isEmpty() && topArtists.isEmpty()) {
            content.addView(label("Play some music and your patterns show up here.", 15f, white50))
        }
    }

    private fun shareTrack(track: Track?) {
        val t = track ?: return
        val text = buildString {
            append(t.title)
            if (t.artist.isNotEmpty()) append(" — ").append(t.artist)
            if (t.source == SOURCE_YOUTUBE) append("\nhttps://music.youtube.com/watch?v=${t.id}")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Share track"))
    }

    // ------------------------------------------------------------ downloads glue

    private fun refreshDownloadButton() {
    }

    private fun downloadCurrent() {
        val t = current ?: return
        if (Downloads.isDownloaded(this, t)) {
            Toast.makeText(this, "Already downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        startDownload(t)
    }

    /** Downloads every not-yet-downloaded track in a collection
     *  (playlist page, Liked Songs, album page) with ONE summary
     *  toast (0.6.11) — the album page used to fire startDownload
     *  per track and stack a toast per song. Local files are
     *  skipped (already on device), tracks already downloaded or
     *  already in flight are skipped, and the Downloads store's
     *  parallel pool (0.6.11) works through the queue 3 at a
     *  time. Returns how many were actually queued. */
    private fun downloadAllTracks(tracks: List<Track>, collectionName: String): Int {
        val dlKeys = Downloads.downloadedKeys(this)
        val todo = tracks.filter {
            it.source != SOURCE_LOCAL &&
                Downloads.key(it) !in dlKeys &&
                !Downloads.isActive(it)
        }
        todo.forEach { Downloads.start(this, it, effectiveDownloadQuality()) }
        if (todo.isEmpty()) {
            Toast.makeText(this, "Everything in $collectionName is already downloaded", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Downloading ${todo.size} track${if (todo.size == 1) "" else "s"} from $collectionName",
                Toast.LENGTH_SHORT
            ).show()
        }
        if (visibleScreen == "Downloads") showDownloads()
        return todo.size
    }

    private fun startDownload(track: Track) {
        if (track.source == SOURCE_LOCAL) {
            Toast.makeText(this, "Local files are already on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (Downloads.isDownloaded(this, track)) {
            Toast.makeText(this, "Already downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        // 0.6.3 (WS-D Bug D): the transfer runs on the Downloads
        // store's own process-lifetime executor. 0.6.2 ran it on
        // THIS activity's executor, whose shutdownNow() in
        // onDestroy interrupted the transfer thread mid-stream —
        // the field report's "Download failed:
        // InterruptedIOException: Thread interrupted" toast, and
        // a download that died whenever the screen did. Leaving,
        // recreating or stacking activities cannot touch it now;
        // events come back through onDownloadEvent.
        Downloads.start(this, track, effectiveDownloadQuality())
        refreshDownloadButton()
        if (visibleScreen == "Downloads") showDownloads()
        Toast.makeText(this, "Downloading ${track.title}\u2026", Toast.LENGTH_SHORT).show()
    }

    /**
     * Download events from the process-level manager (0.6.3):
     * fired on the download thread; everything here hops to the
     * UI thread and re-reads the vault, so rows and buttons
     * always render the store's state, never a cached copy. The
     * failure toast is human — the row carries the reason; the
     * raw exception never reaches the screen.
     */
    private fun onDownloadEvent(key: String, event: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (event == "progress") {
                // 0.6.13 audit fix: progress events fire per
                // chunk; the vault scan (pendingRows reads both
                // state stores) now runs ONLY when a progress row
                // for this key is actually on screen. Off-screen
                // progress costs one map lookup.
                val row = dlProgressViews[key]
                if (row != null) {
                    val st = Downloads.pendingRows(this@MainActivity)
                        .firstOrNull { Downloads.key(it.first) == key }?.second
                    val (bar, tv) = row
                    val pct = st?.progress ?: 0
                    bar.isIndeterminate = pct <= 0
                    if (pct > 0) bar.progress = pct
                    tv.text = "Downloading \u00b7 $pct%"
                }
                refreshDownloadButton()
                return@runOnUiThread
            }
            // Terminal events only: the toast title may need the
            // pending row (a paused/failed track has no entry).
            val pending = Downloads.pendingRows(this@MainActivity)
                .firstOrNull { Downloads.key(it.first) == key }
            val entry = Downloads.entries(this).firstOrNull { Downloads.key(it.track) == key }
            val title = entry?.track?.title ?: pending?.first?.title
            when (event) {
                "done" -> {
                    Toast.makeText(
                        this, "Downloaded: ${title ?: "track"}", Toast.LENGTH_SHORT
                    ).show()
                    // Lyrics ride along with downloads (0.6.12,
                    // Arz: "lyrics are also got download right?"):
                    // the moment a track lands, fetch its lyrics
                    // into the on-device cache on the lyrics
                    // thread, so a downloaded song shows lyrics
                    // OFFLINE too. fetch() is cache-first and
                    // records misses, best-effort and silent.
                    entry?.track?.let { t ->
                        lyricsExecutor.execute {
                            try {
                                Lyrics.fetch(applicationContext, t)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                "paused" -> Toast.makeText(
                    this, "Paused: ${title ?: "track"}", Toast.LENGTH_SHORT
                ).show()
                "removed" -> Toast.makeText(
                    this, "Download removed", Toast.LENGTH_SHORT
                ).show()
                "failed" -> Toast.makeText(
                    this, "Download failed. Open Downloads for details",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshDownloadButton()
            refreshPlaybackUi()
            if (visibleScreen == "Downloads") showDownloads()
        }
    }

    /** Pause: an in-flight transfer stops at the next chunk check;
     *  a queued one is simply re-labeled. */
    private fun pauseDownload(track: Track) {
        Downloads.pause(this, track)
        if (visibleScreen == "Downloads") showDownloads()
    }

    /** Remove: an in-flight transfer aborts and its state row is
     *  dropped on completion; an idle row is dropped immediately. */
    private fun cancelDownload(track: Track) {
        Downloads.removePending(this, track)
        if (visibleScreen == "Downloads") showDownloads()
    }

    private fun sortRowView(
        prefKey: String,
        modes: List<Pair<String, String>>,
        fallback: String,
        rerender: () -> Unit
    ): View {
        val current = SortPrefs.get(this, prefKey, fallback)
        val currentLabel = modes.firstOrNull { it.first == current }?.second ?: modes.first().second
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            rippleRect()
            setOnClickListener {
                showMenu(
                    "Sort by",
                    modes.map { (mode, modeLabel) ->
                        (if (mode == current) "✓  " else "") + modeLabel to {
                            SortPrefs.set(this@MainActivity, prefKey, mode)
                            rerender()
                        }
                    }
                )
            }
        }
        row.addView(label("Sort", 14.5f, white50, mediumTf))
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(label(currentLabel, 14.5f, accent, mediumTf))
        return row
    }

    private fun showDownloads() {
        navRoot("tab:downloads") { showDownloads() }
        if (restoreRoot("Downloads")) return
        generation++
        beginScreen("Downloads", showAvatar = false)
        displayedRootTab = "Downloads"
        dlProgressViews.clear()
        val entries = Downloads.entries(this)
        val pending = Downloads.pendingRows(this)
        if (entries.isEmpty() && pending.isEmpty()) {
            content.addView(sectionTitle("No downloads yet"))
            content.addView(
                label(
                    "Tracks you download from Now Playing or a track's ⋯ menu live here and play offline.",
                    15f, white50
                )
            )
            return
        }
        content.addView(
            statusLine(
                "${entries.size} downloaded · ${fmtBytes(Downloads.storageBytes(this))} on this device"
            )
        )
        if (pending.isNotEmpty()) {
            content.addView(sectionTitle("Not finished"))
            pending.forEachIndexed { i, (track, st) ->
                if (i > 0) content.addView(hairline())
                content.addView(downloadStateRow(track, st))
            }
        }
        if (entries.isNotEmpty()) {
            val mode = SortPrefs.get(this, "downloads", SortPrefs.RECENT)
            val recentFirst = entries.sortedByDescending { it.addedAt }.map { it.track }
            val list = sortTracksByMode(recentFirst, mode)
            content.addView(sectionTitle("${list.size} downloaded"))
            content.addView(
                sortRowView(
                    "downloads",
                    listOf(
                        SortPrefs.RECENT to "Recently added",
                        SortPrefs.TITLE to "Title",
                        SortPrefs.ARTIST to "Artist",
                        SortPrefs.DURATION to "Duration"
                    ),
                    SortPrefs.RECENT
                ) {
                    retainedRoots.remove("Downloads")
                    showDownloads()
                }
            )
            val gen = generation
            addRowsChunked(list, content, queueContext = list, alive = { gen == generation })
        }
    }

    /** One vault row for a track that is NOT fully downloaded yet:
     *  state, live progress while downloading, and the actions that
     *  state honestly supports (Pause/Resume/Retry/Remove). */
    private fun downloadStateRow(track: Track, st: Downloads.Status): LinearLayout {
        val key = Downloads.key(track)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            rippleRect()
            setOnClickListener { play(track) }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 7)
        }
        ArtworkLoader.load(track.artworkSmall ?: track.artworkLarge, img, null, dp(48))
        row.addView(img, LinearLayout.LayoutParams(dp(48), dp(48)))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        text.addView(label(track.title, 16f, Color.WHITE, mediumTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val statusText = when (st.state) {
            Downloads.ST_QUEUED -> "Queued"
            Downloads.ST_DOWNLOADING -> "Downloading · ${st.progress}%"
            Downloads.ST_PAUSED -> "Paused · ${st.progress}% · resumes from the start"
            Downloads.ST_FAILED -> "Failed · ${st.error ?: "unknown error"}"
            else -> st.state
        }
        val statusTv = label(statusText, 13.5f, if (st.state == Downloads.ST_FAILED) accent else white50).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        text.addView(statusTv)
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(row)
        if (st.state == Downloads.ST_DOWNLOADING || st.state == Downloads.ST_PAUSED) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = st.progress
                isIndeterminate = st.state == Downloads.ST_DOWNLOADING && st.progress <= 0
                progressTintList = ColorStateList.valueOf(accent)
            }
            val bLp = LinearLayout.LayoutParams(-1, dp(3))
            bLp.setMargins(dp(65), dp(2), dp(8), dp(2))
            box.addView(bar, bLp)
            if (st.state == Downloads.ST_DOWNLOADING) {
                dlProgressViews[key] = bar to statusTv
            }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(65), dp(2), 0, dp(6))
        }
        fun action(name: String, run: () -> Unit) {
            val tv = label(name, 14f, accent, mediumTf).apply {
                setPadding(0, dp(4), dp(22), dp(4))
                isClickable = true
                setOnClickListener { run() }
            }
            actions.addView(tv)
        }
        when (st.state) {
            Downloads.ST_DOWNLOADING -> {
                action("Pause") { pauseDownload(track) }
                action("Remove") { cancelDownload(track) }
            }
            Downloads.ST_QUEUED -> action("Remove") { cancelDownload(track) }
            Downloads.ST_PAUSED -> {
                action("Resume") { startDownload(track) }
                action("Remove") { cancelDownload(track) }
            }
            Downloads.ST_FAILED -> {
                action("Retry") { startDownload(track) }
                action("Remove") { cancelDownload(track) }
            }
        }
        box.addView(actions)
        return box
    }

    // ------------------------------------------------------------ lyrics overlay

    private fun buildLyricsOverlay(root: FrameLayout) {
        lyricsOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            // Ambient artwork color when available (set again at
            // show time); neutral app background otherwise.
            setBackgroundColor(bgColor)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(48), dp(22), dp(20))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 0.6.13 lyrics header (Apple Music inspo): small cover
        // thumb + title/artist stacked, persistent while lines
        // scroll — the old header was one big title line only.
        lyricsArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            roundedClip(this, 8)
        }
        head.addView(lyricsArt, LinearLayout.LayoutParams(dp(46), dp(46)))
        val headTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        lyricsTitle = label("", 17f, Color.WHITE, boldTf).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headTexts.addView(lyricsTitle)
        lyricsArtist = label("", 13.5f, white55).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headTexts.addView(lyricsArtist)
        head.addView(headTexts, LinearLayout.LayoutParams(0, -2, 1f))
        lyricsTranslitBtn = label("ABC", 15f, accent, boldTf).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            contentDescription = "Transliterate lyrics"
            visibility = View.GONE
            setOnClickListener { onTransliterateTap() }
        }
        head.addView(lyricsTranslitBtn)
        val insightBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            contentDescription = "Lyrics insight"
            setOnClickListener { onLyricsInsightTap() }
        }
        insightBtn.addView(icon(R.drawable.ic_sparkle, accent), LinearLayout.LayoutParams(dp(18), dp(18)))
        val insightLabel = label("Insight", 15f, accent, mediumTf)
        val insightLabelLp = LinearLayout.LayoutParams(-2, -2)
        insightLabelLp.marginStart = dp(5)
        insightBtn.addView(insightLabel, insightLabelLp)
        head.addView(insightBtn)
        val done = label("Done", 16f, accent, mediumTf).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener { hideLyrics() }
        }
        head.addView(done)
        inner.addView(head)
        // Status line (0.6.14): state messages ONLY (unavailable,
        // instrumental, not synchronized). The old permanent
        // "Synced · <source> · tap a line to jump" label and the
        // entire Sync offset row are GONE from this page — Arz:
        // they ruined the aesthetic. Sync offset lives in the
        // Now Playing ⋯ menu now, invisible by default.
        lyricsStatus = label("", 13f, white50).apply { visibility = View.GONE }
        val stLp = LinearLayout.LayoutParams(-1, -2)
        stLp.topMargin = dp(4)
        inner.addView(lyricsStatus, stLp)
        lyricsInsightBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = if (glassOn()) npGlass(16f) else solidBg(16f, Color.argb(120, 0, 0, 0))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            visibility = View.GONE
        }
        val insightLp = LinearLayout.LayoutParams(-1, -2)
        insightLp.topMargin = dp(12)
        inner.addView(lyricsInsightBox, insightLp)
        lyricsInsightKey = null
        lyricsInsightLoading = false
        val scrollWrap = FrameLayout(this)
        val wLp = LinearLayout.LayoutParams(-1, 0, 1f)
        wLp.topMargin = dp(10)
        scrollWrap.layoutParams = wLp
        lyricsScroll = ScrollView(this).apply {
            // 0.6.9: grabbing the lyrics kills any running
            // auto-scroll animation instantly — the reader wins.
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    lyricsScrollAnim?.cancel()
                    lyricsScrollAnim = null
                }
                false
            }
        }
        lyricsList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(40))
        }
        lyricsScroll.addView(lyricsList)
        scrollWrap.addView(lyricsScroll, FrameLayout.LayoutParams(-1, -1))
        // Branded loading state (0.6.14): the living logo,
        // centered over the (empty) list while a fetch runs —
        // no stock spinner anywhere on this page.
        lyricsLoader = EqLogoView(this).apply {
            motionAllowed = { !activityStopped && !reduceMotion() }
            playingProvider = { isPlayingSafe() }
            contentDescription = "Loading lyrics"
            visibility = View.GONE
        }
        val loadLp = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER)
        scrollWrap.addView(lyricsLoader, loadLp)
        inner.addView(scrollWrap)
        lyricsOverlay.addView(inner, FrameLayout.LayoutParams(-1, -1))
        root.addView(lyricsOverlay, FrameLayout.LayoutParams(-1, -1))
    }

    /** One offset shift from the Now Playing ⋯ menu (0.6.14;
     *  the steppers used to live on the lyrics page): shift the
     *  track's own offset by [deltaMs] (seeded from the
     *  effective value so the first shift starts from what is
     *  actually applied), persist immediately, and re-derive
     *  both highlights. */
    private fun adjustLyricOffset(deltaMs: Long) {
        val t = lyricsTrack ?: return
        val now = (LyricOffsets.effectiveMs(this, t) + deltaMs).coerceIn(-5000L, 5000L)
        LyricOffsets.setTrackMs(this, t, now)
        lyricsActiveLine = -2
        lyricsSweepChars = -1
        updateLyricsHighlight()
        npLyricIdx = -2
        updateNpLyricLine()
    }

    private fun onLyricsInsightTap() {
        val track = lyricsTrack ?: current ?: return
        if (!::lyricsInsightBox.isInitialized) return
        if (lyricsInsightLoading) return
        if (lyricsInsightKey == trackKey(track) &&
            lyricsInsightBox.visibility == View.VISIBLE
        ) {
            lyricsInsightBox.visibility = View.GONE
            return
        }
        fetchLyricsInsight(track)
    }

    private fun renderInsightMessage(copy: String, action: String?, track: Track) {
        lyricsInsightBox.removeAllViews()
        lyricsInsightBox.visibility = View.VISIBLE
        lyricsInsightBox.addView(label(copy, 14.5f, white75))
        if (action != null) {
            val btn = pillButton(action, filled = true) {
                if (action == "Open Settings") {
                    hideLyrics()
                    hideNowPlaying()
                    setActiveTab("Settings")
                    showSettings()
                } else if (lyricsRetryTranslit) {
                    lyricsRetryTranslit = false
                    lyricsInsightBox.visibility = View.GONE
                    onTransliterateTap()
                } else {
                    fetchLyricsInsight(track)
                }
            }
            val btnLp = LinearLayout.LayoutParams(dp(168), dp(44))
            btnLp.topMargin = dp(12)
            lyricsInsightBox.addView(btn, btnLp)
        }
    }

    private fun renderLyricsInsight(insight: LyricsInsight) {
        lyricsInsightBox.removeAllViews()
        lyricsInsightBox.visibility = View.VISIBLE
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(icon(R.drawable.ic_sparkle, accent), LinearLayout.LayoutParams(dp(18), dp(18)))
        val title = label("Insight", 14f, Color.WHITE, semiboldTf)
        val titleLp = LinearLayout.LayoutParams(-2, -2)
        titleLp.marginStart = dp(6)
        head.addView(title, titleLp)
        if (insight.mood.isNotEmpty()) {
            val mood = label(insight.mood, 12.5f, accent, mediumTf).apply {
                background = solidBg(
                    999f,
                    Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent))
                )
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            val moodLp = LinearLayout.LayoutParams(-2, -2)
            moodLp.marginStart = dp(10)
            head.addView(mood, moodLp)
        }
        lyricsInsightBox.addView(head)
        val meaning = label(insight.meaning, 15f, Color.WHITE)
        val meaningLp = LinearLayout.LayoutParams(-1, -2)
        meaningLp.topMargin = dp(8)
        lyricsInsightBox.addView(meaning, meaningLp)
        if (insight.themes.isNotEmpty()) {
            val scroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                clipToPadding = false
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, dp(2))
            }
            for (theme in insight.themes) {
                val chip = label(theme, 12.5f, white75, mediumTf).apply {
                    background = solidBg(999f, Color.argb(36, 255, 255, 255))
                    setPadding(dp(11), dp(5), dp(11), dp(5))
                }
                val chipLp = LinearLayout.LayoutParams(-2, -2)
                chipLp.marginEnd = dp(8)
                chip.layoutParams = chipLp
                row.addView(chip)
            }
            scroll.addView(row)
            lyricsInsightBox.addView(scroll)
        }
    }

    private fun fetchLyricsInsight(track: Track) {
        val key = trackKey(track)
        if (!GeminiStore.hasKey(this)) {
            lyricsInsightKey = key
            renderInsightMessage(
                "Lyrics insight runs on your own Gemini key. It is stored only on this device.",
                "Open Settings",
                track
            )
            return
        }
        val myToken = ++lyricsInsightToken
        lyricsInsightKey = key
        lyricsInsightLoading = true
        lyricsInsightBox.removeAllViews()
        lyricsInsightBox.visibility = View.VISIBLE
        val loadingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        loadingRow.addView(
            ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(accent)
            },
            LinearLayout.LayoutParams(dp(20), dp(20))
        )
        val loadingLabel = label("Reading the lyrics...", 14.5f, white75)
        val loadingLp = LinearLayout.LayoutParams(-2, -2)
        loadingLp.marginStart = dp(10)
        loadingRow.addView(loadingLabel, loadingLp)
        lyricsInsightBox.addView(loadingRow)
        lyricsExecutor.execute {
            val cached = GeminiInsightCache.get(this@MainActivity, key)
            if (cached != null) {
                runOnUiThread {
                    if (myToken != lyricsInsightToken) return@runOnUiThread
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    lyricsInsightLoading = false
                    if (lyricsTrack?.let { trackKey(it) } == key) {
                        renderLyricsInsight(cached)
                    }
                }
                return@execute
            }
            val data = try {
                Lyrics.fetch(this@MainActivity, track)
            } catch (_: Throwable) {
                null
            }
            val synced = data?.synced
            val lyricsText = when {
                data == null || data.instrumental -> ""
                synced != null -> synced.joinToString("\n") { it.text }
                else -> data.plainLines.joinToString("\n")
            }.trim()
            if (lyricsText.isEmpty()) {
                runOnUiThread {
                    if (myToken != lyricsInsightToken) return@runOnUiThread
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    lyricsInsightLoading = false
                    if (lyricsTrack?.let { trackKey(it) } == key) {
                        renderInsightMessage(
                            "No lyrics to read for this track yet.", null, track
                        )
                    }
                }
                return@execute
            }
            val result = Gemini.lyricsInsight(
                this@MainActivity, track.title, track.artist, lyricsText
            )
            if (result is GeminiResult.Ok) {
                GeminiInsightCache.put(this@MainActivity, key, result.value)
            }
            runOnUiThread {
                if (myToken != lyricsInsightToken) return@runOnUiThread
                if (isFinishing || isDestroyed) return@runOnUiThread
                lyricsInsightLoading = false
                if (lyricsTrack?.let { trackKey(it) } != key) return@runOnUiThread
                when (result) {
                    is GeminiResult.Ok -> renderLyricsInsight(result.value)
                    is GeminiResult.NoKey -> renderInsightMessage(
                        "Lyrics insight runs on your own Gemini key. It is stored only on this device.",
                        "Open Settings",
                        track
                    )
                    else -> renderInsightMessage(geminiErrorCopy(result), "Retry", track)
                }
            }
        }
    }

    private fun updateTranslitButton() {
        if (!::lyricsTranslitBtn.isInitialized) return
        val show = GeminiParsers.needsTransliteration(lyricsOriginalLines)
        lyricsTranslitBtn.visibility = if (show) View.VISIBLE else View.GONE
        lyricsTranslitBtn.text = when {
            lyricsTranslitLoading -> "..."
            lyricsTranslitOn -> "Original"
            else -> "ABC"
        }
    }

    private fun applyTranslitTexts() {
        val texts = if (lyricsTranslitOn) lyricsTranslitLines else null
        val views = if (lyricsLineViews.isNotEmpty()) lyricsLineViews else lyricsPlainViews
        views.forEachIndexed { i, tv ->
            val original = lyricsOriginalLines.getOrNull(i) ?: return@forEachIndexed
            val shown = texts?.getOrNull(i)?.ifEmpty { original } ?: original
            tv.text = shown.ifEmpty { if (lyricsLineViews.isNotEmpty()) "♪" else " " }
        }
        lyricsActiveLine = -2
        lyricsSweepChars = -1
        updateLyricsHighlight()
        updateTranslitButton()
    }

    private fun onTransliterateTap() {
        val track = lyricsTrack ?: current ?: return
        if (lyricsTranslitLoading) return
        if (lyricsTranslitOn) {
            lyricsTranslitOn = false
            applyTranslitTexts()
            return
        }
        if (lyricsTranslitLines != null) {
            lyricsTranslitOn = true
            applyTranslitTexts()
            return
        }
        val lines = lyricsOriginalLines
        if (lines.isEmpty()) return
        val cacheKey = trackKey(track) + "_" + lines.joinToString("\n").hashCode().toString(16)
        val myToken = ++lyricsTranslitToken
        lyricsTranslitLoading = true
        updateTranslitButton()
        lyricsExecutor.execute {
            val cached = GeminiTranslitCache.get(this@MainActivity, cacheKey)
            val offline = if (cached == null) OfflineTransliterate.transliterate(lines) else null
            val result = when {
                cached != null && cached.size == lines.size -> GeminiResult.Ok(cached)
                offline != null && offline.size == lines.size -> GeminiResult.Ok(offline)
                GeminiStore.hasKey(this@MainActivity) ->
                    Gemini.transliterate(this@MainActivity, lines)
                else -> GeminiResult.NoKey
            }
            if (result is GeminiResult.Ok) {
                GeminiTranslitCache.put(this@MainActivity, cacheKey, result.value)
            }
            runOnUiThread {
                if (myToken != lyricsTranslitToken) return@runOnUiThread
                if (isFinishing || isDestroyed) return@runOnUiThread
                lyricsTranslitLoading = false
                if (lyricsTrack?.let { trackKey(it) } != trackKey(track)) return@runOnUiThread
                when (result) {
                    is GeminiResult.Ok -> {
                        lyricsTranslitLines = result.value
                        lyricsTranslitOn = true
                        applyTranslitTexts()
                    }
                    is GeminiResult.NoKey -> {
                        updateTranslitButton()
                        lyricsInsightKey = trackKey(track)
                        renderInsightMessage(
                            "This script needs Gemini to transliterate. Add your own Gemini key in Settings, or keep the original lyrics.",
                            "Open Settings",
                            track
                        )
                    }
                    else -> {
                        updateTranslitButton()
                        lyricsInsightKey = trackKey(track)
                        lyricsRetryTranslit = true
                        renderInsightMessage(geminiErrorCopy(result), "Retry", track)
                    }
                }
            }
        }
    }

    private fun hideLyrics() {
        handler.removeCallbacks(lyricsTicker)
        if (::lyricsOverlay.isInitialized) {
            Springs.cancel(lyricsOverlay)
            lyricsScrollAnim?.cancel()
            lyricsScrollAnim = null
            lyricsOverlay.visibility = View.GONE
        }
    }

    /** Highlight driver for the lyrics overlay: 150ms cadence so
     *  the active line tracks the player's REAL position closely
     *  (the 500ms progress ticker steps visibly). Self-stops when
     *  the overlay is hidden; the highlight reads positionMs fresh
     *  on every run, so no fabricated interpolation is involved. */
    private val lyricsTicker = object : Runnable {
        override fun run() {
            if (!::lyricsOverlay.isInitialized || lyricsOverlay.visibility != View.VISIBLE) return
            updateLyricsHighlight()
            handler.postDelayed(this, 150)
        }
    }

    /**
     * Opens the lyrics overlay for the current track. Synced (LRC)
     * lyrics highlight line by line from the ticker and tap-to-seek;
     * plain lyrics are labeled "Not synchronized" — timing is never
     * invented. A miss says "Lyrics unavailable", plainly.
     */
    private fun showLyrics(followTrackChange: Boolean = false) {
        val t = current ?: run {
            Toast.makeText(this, "Nothing playing", Toast.LENGTH_SHORT).show()
            return
        }
        ensureOverlays()
        lyricsTrack = t
        // Artwork-color backdrop (0.6.14): the opaque two-color
        // gradient built from this track's palette (see
        // lyricsBackdrop); the neutral background when the
        // ambient toggle is off.
        if (ambientOn()) {
            lyricsOverlay.background = lyricsBackdrop()
        } else {
            lyricsOverlay.setBackgroundColor(bgColor)
        }
        lyricsOverlay.visibility = View.VISIBLE
        // 0.6.9: spring entrance (fade + rise from 24dp) instead
        // of the alpha-only 180ms fade.
        // 0.6.16: the fade is GONE. The overlay's background is
        // fully OPAQUE, so fading the whole surface in over the
        // live player composited both UIs at partial alpha for
        // the length of the spring — the doubled controls and
        // ghost text in Arz's 0.6.15 recording. The entrance is
        // now the rise only: the surface is opaque from the
        // first frame, so what is underneath is never visible
        // through it.
        lyricsOverlay.alpha = 1f
        if (springsOff() || followTrackChange) {
            lyricsOverlay.translationY = 0f
        } else {
            lyricsOverlay.translationY = dp(24).toFloat()
            Springs.translationY(lyricsOverlay, 0f, 0.85f, 650f, instant = false)
        }
        handler.removeCallbacks(lyricsTicker)
        handler.post(lyricsTicker)
        lyricsTitle.text = t.title
        if (::lyricsArtist.isInitialized) lyricsArtist.text = t.artist
        if (::lyricsArt.isInitialized) {
            ArtworkLoader.load(t.artworkSmall ?: t.artworkLarge, lyricsArt)
        }
        val key = Downloads.key(t)
        if (key == lyricsKey && (lyricsLineViews.isNotEmpty() || lyricsLoading)) {
            // Already showing (or already fetching) this track.
            return
        }
        lyricsKey = key
        lyricsInsightToken++
        lyricsTranslitToken++
        lyricsTranslitLoading = false
        lyricsTranslitLines = null
        lyricsTranslitOn = false
        lyricsOriginalLines = emptyList()
        lyricsPlainViews = emptyList()
        lyricsInsightKey = null
        lyricsInsightLoading = false
        if (::lyricsScroll.isInitialized) {
            lyricsScrollAnim?.cancel()
            lyricsScrollAnim = null
            lyricsScroll.scrollTo(0, 0)
        }
        if (::lyricsTranslitBtn.isInitialized) lyricsTranslitBtn.visibility = View.GONE
        if (::lyricsInsightBox.isInitialized) {
            lyricsInsightBox.removeAllViews()
            lyricsInsightBox.visibility = View.GONE
        }
        lyricsSyncedLines = emptyList()
        lyricsLineViews = emptyList()
        lyricsActiveLine = -2
        lyricsSweepChars = -1
        lyricsList.removeAllViews()
        lyricsStatus.text = ""
        lyricsStatus.visibility = View.GONE
        if (::lyricsLoader.isInitialized) lyricsLoader.visibility = View.VISIBLE
        lyricsLoading = true
        // Fine-cadence highlight driver, alive only while the
        // overlay is visible (see lyricsTicker).
        handler.removeCallbacks(lyricsTicker)
        handler.post(lyricsTicker)
        lyricsExecutor.execute {
            val data = try {
                Lyrics.fetch(this@MainActivity, t)
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (lyricsKey != key) return@runOnUiThread
                lyricsLoading = false
                renderLyrics(data)
            }
        }
    }

    private fun renderLyrics(data: LyricsData?) {
        if (::lyricsLoader.isInitialized) lyricsLoader.visibility = View.GONE
        lyricsList.removeAllViews()
        lyricsSyncedLines = emptyList()
        lyricsLineViews = emptyList()
        lyricsPlainViews = emptyList()
        lyricsOriginalLines = emptyList()
        lyricsTranslitLines = null
        lyricsTranslitOn = false
        lyricsActiveLine = -2
        lyricsSweepChars = -1
        if (::lyricsTranslitBtn.isInitialized) lyricsTranslitBtn.visibility = View.GONE
        when {
            data == null -> {
                lyricsStatus.text = "Lyrics unavailable for this track."
                lyricsStatus.visibility = View.VISIBLE
                lyricsList.addView(label("No lyrics provider had this song.", 15f, white50))
                // 0.6.13: the per-provider fetch report is
                // diagnostics — it goes to the log, never the
                // screen (raw internals in the UI read as a bug).
                if (Lyrics.lastReport.isNotEmpty()) {
                    android.util.Log.e("Lyrics", Lyrics.lastReport)
                }
            }
            data.instrumental -> {
                lyricsStatus.text = "Instrumental"
                lyricsStatus.visibility = View.VISIBLE
                lyricsList.addView(label("This track is instrumental.", 15f, white50))
            }
            data.synced != null -> {
                // No status text at all for synced lyrics
                // (0.6.14): the page is the lines, nothing else.
                lyricsStatus.text = ""
                lyricsStatus.visibility = View.GONE
                val lines = data.synced
                lyricsSyncedLines = lines
                // LARGE expressive lines are the hero of this
                // page (Arz's lyrics-edit reference, 0.6.14):
                // upcoming lines sit dim, the current line burns
                // full-bright with the sweep + glow, sung lines
                // dim further (the states are applied in
                // updateLyricsHighlight). The right padding is
                // functional, not cosmetic: the active line's
                // activation scale grows it rightward from its
                // left pivot, and without this slack the grown
                // text ran off the screen edge mid-word (Arz's
                // 0.6.13 screenshot).
                val views = ArrayList<TextView>(lines.size)
                lines.forEach { line ->
                    val tv = label(line.text.ifEmpty { "♪" }, 28f, Color.argb(120, 255, 255, 255), semiboldTf).apply {
                        setPadding(0, dp(10), dp(18), dp(10))
                        isClickable = true
                        setOnClickListener {
                            // Tap-to-seek lands where the highlight
                            // says the line is: offset applied.
                            // 0.6.13: the offset is read AT TAP
                            // TIME — a per-track offset set or
                            // auto-derived after this list rendered
                            // used to be invisible to the tap,
                            // which had captured the render-time
                            // value.
                            val seekOffset = lyricsTrack?.let {
                                LyricOffsets.effectiveMs(this@MainActivity, it)
                            } ?: 0L
                            // The glow leaves the old line HERE:
                            // resetting the active index would
                            // otherwise orphan its shadow (the
                            // highlight's prev-line cleanup keys off
                            // the index being reset).
                            lyricsLineViews.getOrNull(lyricsActiveLine)?.let { setLyricGlow(it, 0) }
                            player?.seekTo((line.timeMs - seekOffset).coerceAtLeast(0L))
                            lyricsActiveLine = -2
                            lyricsSweepChars = -1
                            updateLyricsHighlight()
                        }
                    }
                    views.add(tv)
                    lyricsList.addView(tv)
                }
                lyricsLineViews = views
                lyricsOriginalLines = lines.map { it.text }
                updateTranslitButton()
                updateLyricsHighlight()
            }
            else -> {
                lyricsStatus.text = "Not synchronized"
                lyricsStatus.visibility = View.VISIBLE
                val plainViews = ArrayList<TextView>(data.plainLines.size)
                data.plainLines.forEach { line ->
                    val tv = label(line.ifEmpty { " " }, 16.5f, white75).apply {
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    plainViews.add(tv)
                    lyricsList.addView(tv)
                }
                lyricsPlainViews = plainViews
                lyricsOriginalLines = data.plainLines
                updateTranslitButton()
            }
        }
    }

    /** Ticker hook (500ms): moves the synced-lyrics highlight to the
     *  line the playback position has reached. Cheap no-op whenever
     *  the overlay is closed or the lyrics are plain. */
    private fun updateLyricsHighlight() {
        if (!::lyricsOverlay.isInitialized || lyricsOverlay.visibility != View.VISIBLE) return
        if (lyricsSyncedLines.isEmpty() || lyricsLineViews.isEmpty()) return
        val pos = player?.positionMs ?: return
        // The offset shifts every line's effective start; the
        // highlight reads the same adjusted timeline tap-to-seek
        // uses, so the two can never disagree.
        val offset = lyricsTrack?.let { LyricOffsets.effectiveMs(this, it) } ?: 0L
        val idx = lyricsSyncedLines.indexOfLast { it.timeMs - offset <= pos }
        if (idx != lyricsActiveLine) {
            val prev = lyricsActiveLine
            lyricsLineViews.getOrNull(prev)?.let {
                it.typeface = semiboldTf
                // The glow belongs to the current line ONLY: it leaves
                // with the highlight.
                setLyricGlow(it, 0)
                // 0.6.9: the activation scale leaves with it too.
                Springs.scale(it, 1f, 0.75f, 700f, instant = springsOff())
                // 0.6.14: the sweep spans leave with it (the plain
                // string is re-set, dropping every span), and the
                // sung line DRIFTS UP a few dp as it settles back
                // into the ramp — passed lines recede, they don't
                // just switch off.
                it.text = it.text.toString()
                // 0.6.16: release the activation height lock (see
                // the activation block) so the line measures
                // naturally again.
                if (it.layoutParams.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    it.layoutParams = it.layoutParams.apply {
                        height = ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                }
                Springs.translationY(it, -dp(4).toFloat(), 0.8f, 600f, instant = springsOff())
            }
            lyricsActiveLine = idx
            lyricsSweepChars = -1
            if (idx < 0) {
                // Seeked before the first line (0.6.13 audit fix):
                // NO line is live, so every line returns to the
                // initial upcoming base color — the ramp below would
                // otherwise style distances from a phantom line and
                // the previously active line kept its white read.
                lyricsLineViews.forEach {
                    it.setTextColor(Color.argb(120, 255, 255, 255))
                }
                return
            }
            // 0.6.13 DISTANCE FADE (Apple Music inspo): non-active
            // lines are no longer two flat dim levels — brightness
            // now falls off with DISTANCE from the live line, near
            // lines clearly readable, far lines dissolving into
            // the gradient (blur itself is not available per-
            // TextView without bitmap work the G95 would feel;
            // alpha carries the same read). Sung lines sit lower
            // than upcoming ones at the same distance. Applied on
            // line changes only, over a ±8 window (full list on
            // first derivation and after seeks, when prev == -2).
            applyLyricRamp(full = prev == -2)
            val view = lyricsLineViews.getOrNull(idx) ?: return
            // The active line's BASE is the not-yet-sung read
            // (distance-1 brightness); the karaoke sweep below
            // paints the sung part pure white on top of it.
            view.setTextColor(Color.argb(168, 255, 255, 255))
            view.typeface = boldTf
            // 0.6.16: the luminous halo is REMOVED (was a radius-18
            // shadowLayer). On the phone it did not read as a glow;
            // it read as a blurred second copy of the line, with a
            // bright blob running past the line's end (Arz's
            // 0.6.15 recording, Kaaktaal lines). The sweep's pure
            // white fill on the 168-alpha base carries the active
            // read on its own now. Radius 0 also clears any shadow
            // a pre-0.6.16 state could have left on this view.
            setLyricGlow(view, 0)
            // 0.6.9: the live line grows a touch as it activates
            // (Apple Music's synced-lyrics read), anchored at the
            // left edge where the text starts; transform only, so
            // the list layout never moves. 0.6.14: 1.03, not 1.04,
            // and the line carries right padding now — the grown
            // text stays on screen (see renderLyrics).
            view.pivotX = 0f
            // 0.6.16: pivotY at the TOP too, and the line's height
            // is LOCKED to its laid-out height for its whole
            // active life. The scale previously grew the line
            // about its center, so a two-line active view swelled
            // over its neighbours mid-animation — and a wrapped
            // line re-measured mid-entrance could paint its
            // second line outside its own bounds (the "girl"
            // overlap in Arz's 0.6.15 recording). Growing from
            // the top-left keeps the swell inside the line's own
            // padding, and the locked height makes a mid-flight
            // re-measure structurally unable to collapse the box
            // under wrapped text. Released on deactivation.
            view.pivotY = 0f
            if (view.height > 0 && view.layoutParams.height != view.height) {
                val locked = view.height
                view.layoutParams = view.layoutParams.apply { height = locked }
            }
            Springs.scale(view, 1.03f, 0.75f, 700f, instant = springsOff())
            // 0.6.14: the incoming line RISES IN — it starts a
            // few dp low and springs home as it activates, the
            // lyrics-edit entrance. Transform only, like the
            // scale; with motion off it simply lands at 0.
            if (springsOff()) {
                view.translationY = 0f
            } else {
                view.translationY = dp(10).toFloat()
                Springs.translationY(view, 0f, 0.8f, 620f, instant = false)
            }
            // Keep the current line centered-ish (inspo): a third of
            // the viewport down, not pinned to a fixed offset.
            val y = (view.top - lyricsScroll.height / 3).coerceAtLeast(0)
            scrollLyricsTo(y)
        }
        // Karaoke sweep (0.6.14, Arz's lyrics-edit reference):
        // the sung portion of the ACTIVE line fills bright,
        // character by character, in step with the player's
        // REAL position inside the line's window (this line's
        // start to the next line's start — timing is never
        // fabricated, both ends are LRC timestamps). Runs on
        // every ticker pass, but only rewrites the spans when
        // the filled character count actually moved.
        if (idx < 0) return
        val activeView = lyricsLineViews.getOrNull(idx) ?: return
        val lineStart = lyricsSyncedLines[idx].timeMs - offset
        val lineEnd = lyricsSyncedLines.getOrNull(idx + 1)?.let { it.timeMs - offset }
            ?: (player?.durationMs?.takeIf { it > lineStart } ?: (lineStart + 5000L))
        val spanMs = (lineEnd - lineStart).coerceAtLeast(1L)
        val frac = ((pos - lineStart).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f)
        val plain = activeView.text.toString()
        val swept = (frac * plain.length).toInt().coerceIn(0, plain.length)
        if (swept == lyricsSweepChars || plain.isEmpty()) return
        lyricsSweepChars = swept
        val spanned = android.text.SpannableString(plain)
        if (swept > 0) {
            spanned.setSpan(
                android.text.style.ForegroundColorSpan(Color.WHITE),
                0, swept,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        activeView.text = spanned
    }

    /** Brightness (white alpha) of a non-active lyrics line by
     *  its distance from the live line (0.6.13 distance fade). */
    private fun lyricDimAlpha(distance: Int, sung: Boolean): Int =
        if (sung) {
            when (distance) {
                1 -> 104
                2 -> 80
                else -> 60
            }
        } else {
            when (distance) {
                1 -> 168
                2 -> 128
                3 -> 98
                4 -> 80
                else -> 64
            }
        }

    /** Applies the distance fade around the active line. The
     *  active line itself is styled by the caller (full white,
     *  bold, glow) and skipped here. */
    private fun applyLyricRamp(full: Boolean) {
        val active = lyricsActiveLine
        if (active < 0) return
        val n = lyricsLineViews.size
        if (n == 0) return
        val from = if (full) 0 else maxOf(0, active - 8)
        val to = if (full) n - 1 else minOf(n - 1, active + 8)
        for (i in from..to) {
            if (i == active) continue
            val v = lyricsLineViews[i]
            // 0.6.16: a non-active line must carry NO sweep spans.
            // A ForegroundColorSpan outranks setTextColor, so any
            // path that left a partial white span on a line (the
            // stale lit "You" in Arz's 0.6.15 recording) would
            // otherwise survive every ramp pass forever. Strip
            // the spans here, where every non-active line in the
            // window is re-styled on every line change.
            if (v.text is android.text.Spanned) {
                v.text = v.text.toString()
            }
            // 0.6.16: same for the activation height lock — a
            // line that lost active status through a path that
            // skips the prev-line cleanup (tap-to-seek resets the
            // index first) must not keep its locked height.
            if (v.layoutParams.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                v.layoutParams = v.layoutParams.apply {
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
            }
            val d = kotlin.math.abs(i - active)
            v.setTextColor(
                Color.argb(lyricDimAlpha(d, i < active), 255, 255, 255)
            )
        }
    }

    /** Animated lyrics auto-scroll (0.6.9): a single cancellable
     *  animator glides the scroll to [y]; a user touch on the
     *  lyrics scroll cancels it (buildLyricsOverlay) and a new
     *  line target replaces it, so the highlight never fights
     *  the reader. Motion off keeps the instant scrollTo. */
    private fun scrollLyricsTo(y: Int) {
        lyricsScrollAnim?.cancel()
        lyricsScrollAnim = null
        if (springsOff()) {
            lyricsScroll.scrollTo(0, y)
            return
        }
        val from = lyricsScroll.scrollY
        if (from == y) return
        lyricsScrollAnim = ValueAnimator.ofInt(from, y).apply {
            duration = 380
            interpolator = iosEase
            addUpdateListener { a ->
                if (::lyricsScroll.isInitialized) {
                    lyricsScroll.scrollTo(0, a.animatedValue as Int)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    if (lyricsScrollAnim === a) lyricsScrollAnim = null
                }

                override fun onAnimationCancel(a: android.animation.Animator) {
                    if (lyricsScrollAnim === a) lyricsScrollAnim = null
                }
            })
            start()
        }
    }

    // ------------------------------------------------------------ queue screen

    private fun buildQueueOverlay(root: FrameLayout) {
        queueOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            if (glassOn()) {
                background = GlassBlurDrawable(
                    0f, 0f,
                    { sheetBlurBmp },
                    { glassTinted(Color.argb(182, 12, 12, 16)) },
                    { Color.TRANSPARENT }
                )
            } else {
                setBackgroundColor(Color.argb(250, 0, 0, 0))
            }
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(48), dp(22), dp(20))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(label("Queue", 26f, Color.WHITE, boldTf), LinearLayout.LayoutParams(0, -2, 1f))
        val done = label("Done", 16f, accent, mediumTf).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            setOnClickListener { hideQueue() }
        }
        head.addView(done)
        inner.addView(head)
        // 0.6.3 (audit S1): a RecyclerView with a real
        // LinearLayoutManager — the queue is the one list that
        // owns its viewport, so rows RECYCLE here instead of a
        // 200-track queue building 200 row trees in one pass.
        queueRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            itemAnimator = null
            isVerticalScrollBarEnabled = false
        }
        val sLp = LinearLayout.LayoutParams(-1, 0, 1f)
        sLp.topMargin = dp(8)
        inner.addView(queueRecycler, sLp)
        queueOverlay.addView(inner, FrameLayout.LayoutParams(-1, -1))
        root.addView(queueOverlay, FrameLayout.LayoutParams(-1, -1))
    }

    /** Queue overlay items (0.6.3): the flattened section/row
     *  structure the RecyclerView adapter binds. */
    private sealed class QueueItem {
        object Chips : QueueItem()
        data class Note(val text: String) : QueueItem()
        data class Section(
            val title: String,
            val clear: Boolean,
            val addAll: Boolean = false
        ) : QueueItem()
        data class Row(val track: Track, val isCurrent: Boolean, val queuePos: Int) : QueueItem()
        data class Suggested(val track: Track, val reason: String) : QueueItem()
        data class SmartNote(val text: String, val action: String?) : QueueItem()
    }

    private fun showQueue() {
        ensureOverlays()
        captureSheetBlur { if (::queueOverlay.isInitialized) queueOverlay.invalidate() }
        // Same composition as the hand-built list had (0.6.3,
        // audit S1): mode chips, Now Playing, the manual section
        // with its Clear action, then Next Up — now as adapter
        // items, so opening a 200-track queue binds only the
        // rows on screen instead of building 200 row trees.
        val items = ArrayList<QueueItem>()
        items.add(QueueItem.Chips)
        // 0.6.13: the range check is a real `in indices` — a
        // stale queueIndex PAST the end (queue shrank under it)
        // used to pass the `queueIndex < 0` test and crash on
        // queue[queueIndex] below.
        if (queue.isEmpty() || queueIndex !in queue.indices) {
            items.add(QueueItem.Note("Queue is empty."))
        } else {
            items.add(QueueItem.Section("Now Playing", clear = false))
            items.add(QueueItem.Row(queue[queueIndex], isCurrent = true, queuePos = -1))
            val pos = currentOrderPos()
            val upcoming = if (pos >= 0) playOrder.drop(pos + 1) else emptyList()
            // Spotify's section rule: what the user queued by hand is
            // its own section and plays before the source continuation.
            val manual = upcoming.filter { it in manualIndices }
            val rest = upcoming.filter { it !in manualIndices }
            if (manual.isNotEmpty()) {
                items.add(QueueItem.Section("Next in Queue", clear = true))
                manual.forEach { qi -> items.add(QueueItem.Row(queue[qi], isCurrent = false, queuePos = qi)) }
            }
            if (rest.isNotEmpty()) {
                items.add(QueueItem.Section("Next Up", clear = false))
                rest.forEach { qi -> items.add(QueueItem.Row(queue[qi], isCurrent = false, queuePos = qi)) }
            }
        }
        if (!smartPicksLoading &&
            smartPicksForKey != null &&
            smartPicksForKey != current?.let { trackKey(it) }
        ) {
            smartPicks = emptyList()
            smartPicksNote = null
            smartPicksNoteAction = null
            smartPicksForKey = null
        }
        if (smartPicksLoading) {
            items.add(QueueItem.Section("Suggested for you", clear = false))
            items.add(QueueItem.SmartNote("Asking Gemini for picks...", null))
        } else if (smartPicks.isNotEmpty()) {
            items.add(QueueItem.Section("Suggested for you", clear = false, addAll = true))
            smartPicks.forEach { pick ->
                items.add(QueueItem.Suggested(pick.first, pick.second))
            }
        } else if (smartPicksNote != null) {
            items.add(QueueItem.Section("Suggested for you", clear = false))
            items.add(QueueItem.SmartNote(smartPicksNote!!, smartPicksNoteAction))
        }
        queueItemsRef = items
        queueRecycler.adapter = QueueAdapter(items)
        if (queueTouchHelper == null) {
            queueTouchHelper = ItemTouchHelper(QueueDragCallback())
            queueTouchHelper?.attachToRecyclerView(queueRecycler)
        }
        queueOverlay.visibility = View.VISIBLE
        // 0.6.9: spring entrance (fade + rise from 24dp) instead
        // of the alpha-only 180ms fade.
        if (springsOff()) {
            queueOverlay.alpha = 1f
            queueOverlay.translationY = 0f
        } else {
            queueOverlay.alpha = 0f
            queueOverlay.translationY = dp(24).toFloat()
            Springs.alpha(queueOverlay, 1f, 0.9f, 700f, instant = false)
            Springs.translationY(queueOverlay, 0f, 0.85f, 650f, instant = false)
        }
    }

    /**
     * The queue's RecyclerView adapter (0.6.3, audit S1). Row
     * holders carry a fixed skeleton (art, title, artist,
     * visualizer slot, remove) bound per track — every behavior
     * of the hand-built rows is preserved: tap a non-current row
     * to play it, the current row shows the live visualizer
     * while playing, manual rows carry the remove action. The
     * visualizer set a bind installs leaves the registry through
     * the S4 detach pruning when the holder recycles.
     */
    private inner class QueueAdapter(private val items: MutableList<QueueItem>) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is QueueItem.Chips -> 0
            is QueueItem.Note -> 1
            is QueueItem.Section -> 2
            is QueueItem.Row -> 3
            is QueueItem.Suggested -> 4
            is QueueItem.SmartNote -> 5
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                0 -> {
                    val scroll = HorizontalScrollView(this@MainActivity).apply {
                        isHorizontalScrollBarEnabled = false
                        clipToPadding = false
                        layoutParams = RecyclerView.LayoutParams(-1, -2)
                    }
                    val box = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(10), 0, dp(2))
                    }
                    scroll.addView(box)
                    object : RecyclerView.ViewHolder(scroll) {}
                }
                1 -> {
                    val tv = label("", 15f, white50).apply {
                        setPadding(0, dp(16), 0, 0)
                        layoutParams = RecyclerView.LayoutParams(-1, -2)
                    }
                    object : RecyclerView.ViewHolder(tv) {}
                }
                2 -> SectionHolder()
                4 -> SuggestedHolder()
                5 -> SmartNoteHolder()
                else -> RowHolder()
            }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is QueueItem.Chips -> {
                    val scroll = holder.itemView as HorizontalScrollView
                    val box = scroll.getChildAt(0) as LinearLayout
                    box.removeAllViews()
                    box.addView(modeChip("Shuffle", shuffleOn) { toggleShuffle(); showQueue() })
                    box.addView(modeChip("Smart Shuffle", smartShuffleOn()) { toggleSmartShuffle(); showQueue() })
                    box.addView(
                        modeChip(
                            "Smart picks",
                            smartPicksLoading || smartPicks.isNotEmpty()
                        ) { fetchSmartPicks() }
                    )
                    val repeatText = when (repeatMode) {
                        1 -> "Repeat All"
                        2 -> "Repeat One"
                        else -> "Repeat"
                    }
                    box.addView(modeChip(repeatText, repeatMode > 0) { toggleRepeat(); showQueue() })
                }
                is QueueItem.Note -> (holder.itemView as TextView).text = item.text
                is QueueItem.Section -> (holder as SectionHolder).bind(item)
                is QueueItem.Row -> (holder as RowHolder).bind(item)
                is QueueItem.Suggested -> (holder as SuggestedHolder).bind(item)
                is QueueItem.SmartNote -> (holder as SmartNoteHolder).bind(item)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is RowHolder) holder.vizSlot.removeAllViews()
        }

        inner class SectionHolder : RecyclerView.ViewHolder(
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                    topMargin = dp(24)
                    bottomMargin = dp(6)
                }
            }
        ) {
            val titleView: TextView = label("", 21f, Color.WHITE, boldTf)
            val clearView: TextView = label("Clear", 14.5f, accent, mediumTf).apply {
                setPadding(dp(10), dp(4), dp(2), dp(4))
                isClickable = true
            }

            init {
                val box = itemView as LinearLayout
                box.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
                box.addView(clearView)
            }

            fun bind(item: QueueItem.Section) {
                titleView.text = item.title
                clearView.visibility =
                    if (item.clear || item.addAll) View.VISIBLE else View.GONE
                clearView.text = if (item.addAll) "Add all" else "Clear"
                clearView.setOnClickListener {
                    if (item.addAll) addAllSmartPicks() else clearManualQueue()
                }
            }
        }

        inner class RowHolder : RecyclerView.ViewHolder(
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
        ) {
            val img: ImageView = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                roundedClip(this, 8)
            }
            val titleView: TextView = label("", 16f, Color.WHITE, mediumTf).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistView: TextView = label("", 14f, white50).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val smartView: TextView = label("Smart pick", 11.5f, accent, mediumTf).apply {
                setPadding(0, dp(2), 0, 0)
                visibility = View.GONE
            }
            val vizSlot = FrameLayout(this@MainActivity)
            val removeView: TextView = label("✕", 15f, white50).apply {
                setPadding(dp(10), dp(6), dp(4), dp(6))
                isClickable = true
                contentDescription = "Remove from queue"
                setOnClickListener { if (queuePos >= 0) removeFromQueue(queuePos) }
            }
            var queuePos: Int = -1
            var boundTrack: Track? = null
            var boundCurrent: Boolean = false

            init {
                val row = itemView as LinearLayout
                row.addView(img, LinearLayout.LayoutParams(dp(46), dp(46)))
                val text = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                }
                text.addView(titleView)
                text.addView(artistView)
                text.addView(smartView)
                row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(vizSlot)
                row.addView(removeView)
                row.setOnClickListener {
                    val t = boundTrack
                    if (!boundCurrent && t != null) {
                        hideQueue()
                        play(t)
                    }
                }
            }

            fun bind(item: QueueItem.Row) {
                boundTrack = item.track
                boundCurrent = item.isCurrent
                queuePos = item.queuePos
                titleView.text = item.track.title
                titleView.setTextColor(if (item.isCurrent) accent else Color.WHITE)
                artistView.text = item.track.artist
                ArtworkLoader.load(
                    item.track.artworkSmall ?: item.track.artworkLarge, img, null, dp(46)
                )
                smartView.visibility =
                    if (!item.isCurrent && trackKey(item.track) in smartPickKeys) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                vizSlot.removeAllViews()
                if (item.isCurrent && isPlayingSafe()) vizSlot.addView(visualizer())
                removeView.visibility =
                    if (!item.isCurrent && item.queuePos >= 0) View.VISIBLE else View.GONE
                if (item.isCurrent) {
                    itemView.background = null
                } else {
                    itemView.rippleRect()
                }
            }
        }

        inner class SuggestedHolder : RecyclerView.ViewHolder(
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
        ) {
            val img: ImageView = ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                roundedClip(this, 8)
            }
            val titleView: TextView = label("", 16f, Color.WHITE, mediumTf).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistView: TextView = label("", 14f, white50).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val reasonView: TextView = label("", 12.5f, accent, mediumTf).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            val addView: ImageView = icon(R.drawable.ic_add_circle, accent).apply {
                setPadding(dp(6), dp(6), dp(6), dp(6))
                contentDescription = "Add to queue"
                setOnClickListener { boundTrack?.let { addSmartPick(it) } }
            }
            var boundTrack: Track? = null

            init {
                val row = itemView as LinearLayout
                row.addView(img, LinearLayout.LayoutParams(dp(46), dp(46)))
                val text = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, dp(8), 0)
                }
                text.addView(titleView)
                text.addView(artistView)
                text.addView(reasonView)
                row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(addView, LinearLayout.LayoutParams(dp(40), dp(40)))
            }

            fun bind(item: QueueItem.Suggested) {
                boundTrack = item.track
                titleView.text = item.track.title
                artistView.text = item.track.artist
                reasonView.text = item.reason
                reasonView.visibility = if (item.reason.isEmpty()) View.GONE else View.VISIBLE
                ArtworkLoader.load(
                    item.track.artworkSmall ?: item.track.artworkLarge, img, null, dp(46)
                )
            }
        }

        inner class SmartNoteHolder : RecyclerView.ViewHolder(
            LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(10))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
        ) {
            val noteView: TextView = label("", 14.5f, white50)
            val actionView: TextView = label("", 14.5f, accent, mediumTf).apply {
                setPadding(0, dp(8), dp(16), dp(6))
                isClickable = true
            }
            var boundAction: String? = null

            init {
                val box = itemView as LinearLayout
                box.addView(noteView)
                box.addView(actionView)
                actionView.setOnClickListener {
                    if (boundAction == "Open Settings") {
                        hideQueue()
                        hideNowPlaying()
                        setActiveTab("Settings")
                        showSettings()
                    } else {
                        fetchSmartPicks()
                    }
                }
            }

            fun bind(item: QueueItem.SmartNote) {
                noteView.text = item.text
                boundAction = item.action
                actionView.text = item.action ?: ""
                actionView.visibility = if (item.action == null) View.GONE else View.VISIBLE
            }
        }
    }

    private inner class QueueDragCallback :
        ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {

        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder
        ): Int {
            val item = queueItemsRef?.getOrNull(viewHolder.bindingAdapterPosition)
            val draggable = item is QueueItem.Row && !item.isCurrent && item.queuePos >= 0
            return if (draggable) {
                makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            } else {
                0
            }
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean {
            val items = queueItemsRef ?: return false
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            val a = items.getOrNull(from) as? QueueItem.Row ?: return false
            val b = items.getOrNull(to) as? QueueItem.Row ?: return false
            if (a.isCurrent || b.isCurrent || a.queuePos < 0 || b.queuePos < 0) return false
            if ((a.queuePos in manualIndices) != (b.queuePos in manualIndices)) return false
            val pa = playOrder.indexOf(a.queuePos)
            val pb = playOrder.indexOf(b.queuePos)
            if (pa < 0 || pb < 0) return false
            val newOrder = playOrder.toMutableList()
            newOrder[pa] = b.queuePos
            newOrder[pb] = a.queuePos
            playOrder = newOrder
            java.util.Collections.swap(items, from, to)
            (recyclerView.adapter as? QueueAdapter)?.notifyItemMoved(from, to)
            return true
        }

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
    }

    private fun modeChip(text: String, active: Boolean, onClick: () -> Unit): TextView {
        val chip = label(text, 13.5f, if (active) accent else white55, boldTf).apply {
            gravity = Gravity.CENTER
            background = if (active) {
                solidBg(999f, Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)))
            } else {
                solidBg(999f, Color.argb(24, 255, 255, 255))
            }
            setPadding(dp(14), dp(7), dp(14), dp(7))
            isClickable = true
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.marginEnd = dp(10)
        chip.layoutParams = lp
        return chip
    }

    /** Queue section header with an optional Clear action (Apple:
     *  Clear empties only the manually queued part). */

    private fun clearManualQueue() {
        if (manualIndices.isEmpty()) return
        val keep = queue.indices.filter { it == queueIndex || it !in manualIndices }
        if (keep.size == queue.size) return
        val keepSet = keep.toSet()
        playOrder = playOrder.filter { it in keepSet }.map { keep.indexOf(it) }
        queue = keep.map { queue[it] }
        queueIndex = keep.indexOf(queueIndex)
        manualIndices.clear()
        showQueue()
    }

    private fun hideQueue() {
        if (::queueOverlay.isInitialized) {
            Springs.cancel(queueOverlay)
            queueOverlay.visibility = View.GONE
        }
    }

    /** Removes one non-current track from the queue, remapping the
     *  play order and the manual-queue set through the same index
     *  shift clearManualQueue uses. The current track is never
     *  removable here (it has no ✕). */
    private fun removeFromQueue(qi: Int) {
        if (qi !in queue.indices || qi == queueIndex) return
        val kept = queue.indices.filter { it != qi }
        val oldToNew = kept.mapIndexed { newIdx, oldIdx -> oldIdx to newIdx }.toMap()
        playOrder = playOrder.filter { it != qi }.map { oldToNew.getValue(it) }
        val newManual = manualIndices.filter { it != qi }.map { oldToNew.getValue(it) }
        manualIndices.clear()
        manualIndices.addAll(newManual)
        queue = kept.map { queue[it] }
        if (qi < queueIndex) queueIndex -= 1
        showQueue()
    }


    // ---------------------------------------------------------------- recents

    private fun loadRecents(): List<Track> {
        val raw = getPreferences(MODE_PRIVATE).getString("recent_tracks", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Track(
                    o.getString("id"), o.getString("title"), o.getString("artist"),
                    o.optInt("duration"),
                    o.optString("artworkSmall", null)?.takeIf { it.isNotEmpty() },
                    o.optString("artworkLarge", null)?.takeIf { it.isNotEmpty() },
                    o.optString("source", SOURCE_AUDIUS),
                    o.optString("artistId", null)?.takeIf { it.isNotEmpty() },
                    o.optString("album", null)?.takeIf { it.isNotEmpty() },
                    o.optString("albumId", null)?.takeIf { it.isNotEmpty() }
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveRecent(track: Track) {
        recentTracks.removeAll { it.id == track.id && it.source == track.source }
        recentTracks.add(0, track)
        while (recentTracks.size > 10) recentTracks.removeAt(recentTracks.size - 1)
        // 0.6.3 (audit S10): the in-memory list above is the
        // synchronous truth; the JSON serialize + prefs write move
        // to the order-preserving stats thread, off play()'s
        // main-thread prelude.
        persistRecents()
    }

    private fun persistRecents() {
        val snapshot = ArrayList(recentTracks)
        statsExecutor.execute {
            val arr = JSONArray()
            snapshot.forEach { t ->
                arr.put(JSONObject().apply {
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
                })
            }
            getPreferences(MODE_PRIVATE).edit()
                .putString("recent_tracks", arr.toString()).apply()
        }
    }

    // ---------------------------------------------------------------- helpers kept from the original UI

    /** Leading glyph per switch-setting (0.6.1 icon pass — Arz:
     *  "add icons at settings"): drawn in the app's stroke
     *  language, one per row, secondary tint. */
    private fun settingIconRes(name: String): Int? = when (name) {
        "Data saver" -> R.drawable.ic_download
        "Autoplay" -> R.drawable.ic_next
        "Gapless playback" -> R.drawable.ic_queue
        "Ambient color from artwork" -> R.drawable.ic_ambient
        "Visualizer" -> R.drawable.ic_visual
        "Glass effects" -> R.drawable.ic_glass
        "Compact mini-player" -> R.drawable.ic_compact
        "Reduce motion" -> R.drawable.ic_motion
        "Smart suggestions" -> R.drawable.ic_sparkle
        else -> null
    }

    private fun setting(name: String, default: Boolean, onChange: ((Boolean) -> Unit)? = null): View {
        val key = "setting_$name"
        val sw = Switch(this).apply {
            text = name
            textSize = 16f
            setTextColor(Color.WHITE)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(accent, Color.argb(160, 255, 255, 255)))
            trackTintList = ColorStateList(states, intArrayOf(Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)), Color.argb(60, 255, 255, 255)))
            isChecked = getPreferences(MODE_PRIVATE).getBoolean(key, default)
            setOnCheckedChangeListener { _, checked ->
                getPreferences(MODE_PRIVATE).edit().putBoolean(key, checked).apply()
                if (name == "Visualizer") {
                    updateVisualizerState()
                }
                if (name == "Compact mini-player") {
                    // 0.6.13: re-layout through the shared
                    // helper (height AND padding) — the old
                    // inline path set a 48dp height over 58dp
                    // of content (42 artwork + 16 padding) and
                    // the bar clipped its own contents.
                    applyMiniSize()
                    // The layout listener re-fits the content inset.
                }
                onChange?.invoke(checked)
            }
        }
        // Icon slot (0.6.1; 24dp since 0.6.4 WS-3): same slot
        // geometry as the tappable rows, and the same 60dp row
        // floor, so toggle rows and tappable rows share one
        // rhythm down the whole Settings screen. Toggle rows
        // had NO vertical padding before WS-3.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            minimumHeight = dp(60)
        }
        settingIconRes(name)?.let { res ->
            val ivLp = LinearLayout.LayoutParams(dp(24), dp(24))
            ivLp.marginEnd = dp(14)
            row.addView(icon(res, white55), ivLp)
        }
        row.addView(sw, LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    private fun visualizer(permanent: Boolean = false): LinearLayout {
        val bars = ArrayList<View>(4)
        val layout = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(2), 0)
            for (height in listOf(6, 12, 16, 9)) {
                val bar = View(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.argb(217, 255, 255, 255))
                        cornerRadius = dp(2).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(4), dp(height)).apply {
                        setMargins(dp(1), 0, dp(1), 0)
                    }
                    // The pulse scales bars from their base.
                    pivotY = dp(height).toFloat()
                }
                bars.add(bar)
                addView(bar)
            }
        }
        val arr = bars.toTypedArray()
        if (permanent) {
            miniVisualizerBars = arr
        } else {
            // Rows rebuild wholesale on every render; prune the
            // registry so detached sets don't accumulate.
            // 0.6.13: prune ONLY the detached — the old
            // size-triggered clear() wiped LIVE sets too, and
            // rows rebuilt at that moment lost their animation
            // silently (a clear at render-time races the sets
            // other visible rows just registered).
            visualizerBarSets.removeAll { set ->
                set.firstOrNull()?.isAttachedToWindow != true
            }
            visualizerBarSets.add(arr)
            // Registry hygiene (0.6.3, audit S4): a set leaves
            // the registry when its row leaves the window, so
            // the ~30fps writers never animate discarded trees.
            // Tab retention snapshots the registry BEFORE the
            // detach and re-registers on restore, so retained
            // rows keep their sets across tab switches.
            layout.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    visualizerBarSets.remove(arr)
                }
            })
        }
        return layout
    }

    private fun fetch(path: String): List<Track>? {
        return try {
            val connection = (URL("https://api.audius.co/v1$path&app_name=arzxsh").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
            }
            if (connection.responseCode !in 200..299) return null
            val data = JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getJSONArray("data")
            List(data.length()) { index ->
                val item = data.getJSONObject(index)
                val art = item.optJSONObject("artwork")
                Track(
                    item.getString("id"), item.getString("title"),
                    item.getJSONObject("user").getString("name"), item.optInt("duration"),
                    art?.optString("150x150", null)?.takeIf { it.isNotEmpty() },
                    // Hero variant: 1000x1000 where the API exposes
                    // it (480x480 stretched over Now Playing was the
                    // other half of the "low quality cover art").
                    art?.optString("1000x1000", null)?.takeIf { it.isNotEmpty() }
                        ?: art?.optString("480x480", null)?.takeIf { it.isNotEmpty() }
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------- v6.1: back navigation

    /** Marks [restore] as the root of the current tab, dropping
     *  any content-screen history. Called at the top of every tab
     *  root screen; a no-op while a pop is re-rendering. */
    private fun navRoot(key: String, restore: () -> Unit) {
        if (navRestoring) return
        navStack.clear()
        navStack.add(NavEntry(key, restore))
    }

    /** Pushes a content screen onto the back-stack. Re-entering
     *  the SAME screen (a refresh re-render, e.g. after a rename)
     *  replaces the top entry instead of stacking a duplicate, so
     *  Back never lands on the screen you're already looking at. */
    private fun pushNav(key: String, restore: () -> Unit) {
        if (navRestoring) return
        val top = navStack.lastOrNull()
        if (top != null && top.key == key) {
            navStack[navStack.lastIndex] = NavEntry(key, restore)
        } else {
            navStack.add(NavEntry(key, restore))
        }
    }

    /** Pops exactly one level: re-renders the screen beneath the
     *  current one. Returns false at a tab root (nothing to pop),
     *  where the system Back behavior takes over. */
    private fun goBack(): Boolean {
        if (navStack.size <= 1) return false
        navStack.removeAt(navStack.lastIndex)
        val target = navStack.last()
        navRestoring = true
        try {
            target.restore()
        } finally {
            navRestoring = false
        }
        return true
    }

    /** The shared back-arrow affordance (36dp, soft circle). */
    private fun backArrowView(): ImageView = icon(R.drawable.ic_back, Color.WHITE).apply {
        contentDescription = "Back"
        background = GradientDrawable().apply {
            setColor(Color.argb(30, 255, 255, 255))
            shape = GradientDrawable.OVAL
        }
        setPadding(dp(7), dp(7), dp(7), dp(7))
        setOnClickListener { goBack() }
    }

    /** Back-arrow row for the custom-header screens (artist,
     *  album, remote playlist), which don't use [beginScreen].
     *  Adds nothing at a tab root (stack size 1). Called at screen
     *  entry AND after the async re-render replaces the content. */
    private fun addScreenBackArrow() {
        if (navStack.size <= 1) return
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(backArrowView(), LinearLayout.LayoutParams(dp(36), dp(36)))
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.bottomMargin = dp(4)
        row.layoutParams = lp
        content.addView(row)
    }

    // ------------------------------------------------- v6.1: tab-root retention

    /**
     * A retained tab-root screen: its detached view tree, scroll
     * position, build time, data fingerprint and visualizer bar
     * registrations. Retention is BOUNDED by design: at most the
     * four roots Home / Search / Library / Downloads. Pushed pages
     * are never retained, and Settings is deliberately excluded —
     * it has no fetch cost and its switches must always render
     * live state.
     */
    private class RetainedRoot(
        val children: List<View>,
        val scrollY: Int,
        var builtAtMs: Long,
        val fingerprint: Int,
        val barSets: List<Array<View>>
    )

    private val retainedRoots = LinkedHashMap<String, RetainedRoot>()

    /** The tab root currently on screen, or null on pushed
     *  screens, overlays and Settings. */
    private var displayedRootTab: String? = null

    /** Home is retained only when SETTLED: main render landed and
     *  no Made-for-You mix fetch still in flight — a retained
     *  skeleton would be a frozen lie. */
    private var homeMainDone = false
    private var homeMixPending = false
    private var homeWarmToken = 0

    /** Search is retained only when no search is in flight. */
    private var searchInFlight = false

    /** Incremented whenever a render replaces the content
     *  (beginScreen) and on every fresh Search build: a search
     *  completion renders only while its captured epoch is still
     *  current. Unlike the build-time generation, the epoch is a
     *  FIELD — searches started from a restored Search screen
     *  capture the live value and can complete. */
    private var searchEpoch = 0

    private val homeTtlMs = 30L * 60L * 1000L

    /** Detaches the displayed tab root's tree into the retention
     *  cache. Called whenever a render is about to replace the
     *  content (beginScreen + the custom-header screens). */
    private fun saveCurrentRoot() {
        val tab = displayedRootTab ?: return
        displayedRootTab = null
        val settled = when (tab) {
            "Home" -> homeMainDone && !homeMixPending
            "Search" -> !searchInFlight
            // Chunked list builds (0.6.3) must have landed: a
            // half-built Downloads/Library tree is not a root
            // worth retaining.
            "Downloads", "Library" -> chunkBuildsInFlight == 0
            else -> true
        }
        if (!settled) {
            retainedRoots.remove(tab)
            return
        }
        val kids = ArrayList<View>(content.childCount)
        for (i in 0 until content.childCount) kids.add(content.getChildAt(i))
        content.removeAllViews()
        val sv = content.parent as? ScrollView
        retainedRoots[tab] = RetainedRoot(
            kids,
            sv?.scrollY ?: 0,
            System.currentTimeMillis(),
            rootFingerprint(tab),
            ArrayList(visualizerBarSets)
        )
        // Retention trim (0.6.3, audit S8): at most TWO tab trees
        // stay resident — Home (the anchor) plus the most recent
        // other tab. A third full tree (with its bitmaps) was
        // memory the Helio G95 felt as GC pressure everywhere.
        // An evicted tab simply rebuilds on next visit, exactly
        // like a fingerprint miss today; restore semantics from
        // the user's side are unchanged.
        while (retainedRoots.size > 2) {
            val victim = retainedRoots.keys.firstOrNull { it != "Home" && it != tab } ?: break
            retainedRoots.remove(victim)
        }
    }

    /** Cheap local fingerprints: if the underlying data changed
     *  while the tab was away, the retained tree is dropped and
     *  the tab rebuilds. No network involved in any of these.
     *  0.6.3 (audit S2/S6): these are O(1) — the Library stores
     *  read from their in-memory caches (sizes only, no JSON
     *  parse) and Downloads keeps a versioned index counter
     *  instead of stat-ing every file on every navigation. */
    private fun rootFingerprint(tab: String): Int = when (tab) {
        "Library" -> {
            val ps = Playlists.all(this)
            ps.size * 131 + ps.sumOf { it.tracks.size } * 17 + Favorites.liked(this).size
        }
        "Downloads" -> Downloads.fingerprint(this)
        "Search" -> sourceMode().hashCode()
        else -> 0
    }

    /** Re-attaches a retained root: instant, no fetch, no
     *  skeleton. False when there is no usable entry and the
     *  caller must rebuild. */
    private fun restoreRoot(tab: String): Boolean {
        // The outgoing root (if any) is saved first: restore never
        // destroys a sibling tab's retained tree.
        saveCurrentRoot()
        val entry = retainedRoots[tab] ?: return false
        if (tab == "Downloads" && Downloads.anyActive()) return false
        if (entry.fingerprint != rootFingerprint(tab)) {
            retainedRoots.remove(tab)
            return false
        }
        generation++
        content.removeAllViews()
        entry.children.forEach { content.addView(it) }
        visualizerBarSets.clear()
        visualizerBarSets.addAll(entry.barSets)
        visibleScreen = when (tab) {
            "Home" -> "Listen Now"
            else -> tab
        }
        val sv = content.parent as? ScrollView
        val y = entry.scrollY
        if (sv != null) sv.post { sv.scrollTo(0, y) }
        displayedRootTab = tab
        // Tab-switch motion (0.6.10): a RETAINED root used to swap
        // in with no transition at all — the 0.6.9 tab fade/slide
        // lived only in beginScreen, which warm switches never
        // reach, so most real tab taps changed screens instantly
        // and abruptly (part of why switches felt unresponsive:
        // no motion answered the tap). Same spring pair as
        // beginScreen, transform + alpha only, and motion-off
        // pins the values instead of freezing mid-flight.
        if (springsOff()) {
            content.alpha = 1f
            content.translationY = 0f
        } else {
            content.alpha = 0f
            content.translationY = dp(6).toFloat()
            Springs.alpha(content, 1f, 0.9f, 800f, instant = false)
            Springs.translationY(content, 0f, 0.88f, 750f, instant = false)
        }
        return true
    }

    private fun beginScreen(title: String, showAvatar: Boolean) {
        saveCurrentRoot()
        searchEpoch++
        visibleScreen = title
        visualizerBarSets.clear()
        clearSkeletons()
        content.removeAllViews()
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The avatar must never be cut by the row's bounds (below).
            clipChildren = false
            if (showAvatar) {
                // Root cause of the clipped avatar (v4 screenshots):
                // the row's height was driven by the TITLE's text
                // metrics — at smaller font scales the 32sp title
                // measures ~31dp, less than the avatar's 34dp + margin
                // footprint — and the row clipped the circle's bottom.
                // The row now guarantees room for the full circle.
                minimumHeight = dp(44)
            }
        }
        // Back arrow (0.6.1): present exactly when the back-stack
        // has somewhere to go — content screens get it, the five
        // tab roots (stack size 1) never do.
        if (navStack.size > 1) {
            val bLp = LinearLayout.LayoutParams(dp(36), dp(36))
            bLp.marginEnd = dp(10)
            head.addView(backArrowView(), bLp)
        }
        head.addView(label(title, 34f, Color.WHITE, semiboldTf).apply {
            letterSpacing = -0.02f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (showAvatar) {
            // Local profile corner (0.6.4, WS-2): the profile
            // photo when one is set, else the display-name
            // initial on a SOLID theme-accent circle — the old
            // accent→purple gradient is gone (it read as stock
            // AI decoration). Tapping opens the profile sheet.
            val avatarBox = FrameLayout(this).apply {
                isClickable = true
                contentDescription = "Profile"
                setOnClickListener { showProfileSheet() }
            }
            fillAvatar(avatarBox, 34)
            avatarBoxes.add(WeakReference(avatarBox))
            // No top margin (vertical centering handles placement);
            // the end side keeps the content's standard 22dp inset via
            // the content padding, aligned with every other row.
            val aLp = LinearLayout.LayoutParams(dp(34), dp(34))
            aLp.marginStart = dp(10)
            head.addView(avatarBox, aLp)
        }
        if (title == "Listen Now") {
            // Brand lockup (0.6.4, WS-4/WS-5): the living
            // Equalizer A + wordmark as a compact brand row
            // ABOVE the title — beside it would crowd the 32sp
            // headline and the corner avatar; stacked, the
            // composition reads brand → screen → content and
            // the title stays the biggest type on the screen.
            // Listen Now only.
            val brand = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(10))
            }
            val logo = EqLogoView(this).apply {
                motionAllowed = { !activityStopped && !reduceMotion() }
                playingProvider = { isPlayingSafe() }
                contentDescription = "arzxsh"
            }
            brand.addView(logo, LinearLayout.LayoutParams(dp(28), dp(28)))
            val wm = label("arzxsh", 17f, Color.WHITE, semiboldTf)
            val wmLp = LinearLayout.LayoutParams(-2, -2)
            wmLp.marginStart = dp(9)
            brand.addView(wm, wmLp)
            content.addView(brand, 0)
        }
        content.addView(head)
        // Tab/page switches (0.6.9): fade + an 8dp vertical
        // slide on one cheap spring pair, replacing the flat
        // 150ms fade — no stagger, nothing per-row, transform
        // and alpha only.
        if (springsOff()) {
            content.alpha = 1f
            content.translationY = 0f
        } else {
            content.alpha = 0f
            content.translationY = dp(8).toFloat()
            Springs.alpha(content, 1f, 0.9f, 800f, instant = false)
            Springs.translationY(content, 0f, 0.88f, 750f, instant = false)
        }
        // 0.6.9: a new screen is new content behind the chrome —
        // recapture its blur once this layout settles.
        // 0.6.10: delayed + coalesced (was an immediate post):
        // the capture must land AFTER the switch's first frames
        // and any tap that follows them, never in their way.
        handler.removeCallbacks(chromeBlurRefresh)
        handler.postDelayed(chromeBlurRefresh, 500)
    }

    // ------------------------------------------------- local profile (0.6.4, WS-2)

    /** (Re)renders an avatar into [box] at [sizeDp]: the
     *  profile photo (center-cropped, circle-clipped) when one
     *  is set, else the display-name initial on a solid
     *  theme-accent circle. Used by the header corner (34dp)
     *  and the profile sheet preview (96dp). */
    private fun fillAvatar(box: FrameLayout, sizeDp: Int) {
        box.removeAllViews()
        val bmp = Profile.photoBitmap(this, dp(sizeDp))
        if (bmp != null) {
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                clipToOutline = true
            }
            box.addView(iv, FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
        } else {
            val tv = label(
                Profile.initial(this), sizeDp * 0.42f, Color.WHITE, boldTf
            ).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(accent)
                    shape = GradientDrawable.OVAL
                }
            }
            box.addView(tv, FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
        }
    }

    /** Refreshes every live header avatar after a profile
     *  change (tab retention can keep several roots alive).
     *  Dead weak references are pruned as they are found. */
    private fun refreshAvatars() {
        val iter = avatarBoxes.iterator()
        while (iter.hasNext()) {
            val box = iter.next().get()
            if (box == null) iter.remove() else fillAvatar(box, 34)
        }
    }

    /**
     * The profile sheet: current picture (tap it — or the photo
     * row — to change it), an editable display name, and photo
     * removal. Everything is local (see Profile): no account,
     * no server, works signed-out forever. When v7's Google
     * sign-in ships, the Google photo/name take precedence and
     * this becomes the fallback — not built here.
     */
    private fun showProfileSheet() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
        }
        val preview = FrameLayout(this).apply {
            isClickable = true
            contentDescription = "Change profile photo"
            setOnClickListener { launchProfilePhotoPicker() }
        }
        fillAvatar(preview, 96)
        val pLp = LinearLayout.LayoutParams(dp(96), dp(96))
        pLp.gravity = Gravity.CENTER_HORIZONTAL
        box.addView(preview, pLp)
        profilePreviewBox = preview
        box.addView(label("On this device only — no account, nothing uploaded", 12.5f, white50).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        val nameLabel = label("Display name", 13f, white50, semiboldTf)
        val nlLp = LinearLayout.LayoutParams(-1, -2)
        nlLp.topMargin = dp(18)
        box.addView(nameLabel, nlLp)
        val nameInput = EditText(this).apply {
            setText(Profile.displayName(this@MainActivity))
            hint = "Your name"
            setTextColor(Color.WHITE)
            setHintTextColor(white50)
            typeface = regularTf
            setTextSize(15.5f)
            background = solidBg(10f, surface2)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            filters = arrayOf(InputFilter.LengthFilter(40))
            isSingleLine = true
        }
        val niLp = LinearLayout.LayoutParams(-1, -2)
        niLp.topMargin = dp(8)
        niLp.bottomMargin = dp(8)
        box.addView(nameInput, niLp)
        box.addView(
            settingsRow(
                if (Profile.hasPhoto(this)) "Change photo" else "Set photo",
                "Pick from your photos",
                iconRes = R.drawable.ic_image
            ) { launchProfilePhotoPicker() }
        )
        if (Profile.hasPhoto(this)) {
            box.addView(
                settingsRow("Remove photo", null, errorColor, iconRes = R.drawable.ic_trash) {
                    Profile.removePhoto(this@MainActivity)
                    refreshAvatars()
                    // Rebuild the sheet so the photo rows match
                    // the new state (Remove disappears).
                    profileDialog?.dismiss()
                    showProfileSheet()
                }
            )
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Profile")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                Profile.setDisplayName(this, nameInput.text.toString())
                refreshAvatars()
            }
            .setNegativeButton("Cancel", null)
            .create()
        profileDialog = dialog
        dialog.setOnDismissListener {
            if (profileDialog === dialog) {
                profileDialog = null
                profilePreviewBox = null
            }
        }
        dialog.show()
        glassifyDialog(dialog)
    }

    /** System photo picker — NO storage permission: API 33+
     *  gets the dedicated photo picker (ACTION_PICK_IMAGES),
     *  older versions the document picker in image mode. The
     *  returned URI's read grant is transient, so the result
     *  handler copies the image into private storage at once. */
    private fun launchProfilePhotoPicker() {
        val intent = if (android.os.Build.VERSION.SDK_INT >= 33) {
            Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }
        } else {
            Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
        }
        try {
            startActivityForResult(intent, reqProfilePhoto)
        } catch (_: Exception) {
            Toast.makeText(this, "No photo picker available on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun onProfilePhotoPicked(uri: Uri) {
        executor.execute {
            val ok = Profile.savePhotoFromUri(this@MainActivity, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    refreshAvatars()
                    profilePreviewBox?.let { fillAvatar(it, 96) }
                    Toast.makeText(
                        this@MainActivity, "Profile photo set", Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this@MainActivity, "Couldn't use that photo", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun sectionTitle(text: String): TextView {
        val tv = label(text, 22f, Color.WHITE, semiboldTf).apply {
            letterSpacing = -0.01f
        }
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.topMargin = dp(28)
        lp.bottomMargin = dp(10)
        tv.layoutParams = lp
        return tv
    }

    private fun label(text: String, size: Float, color: Int, tf: Typeface = regularTf) = TextView(this).apply {
        this.text = text
        setTextSize(size)
        setTextColor(color)
        typeface = tf
        setPadding(0, dp(2), 0, dp(2))
    }

    override fun onDestroy() {
        // Invalidate in-flight playback work FIRST (0.6.3, WS-D
        // Bug A): resolution completions and ladder steps check
        // playToken, and after this bump none of them may build
        // or start a player inside this dying instance.
        playToken++
        suppressPlayToken = playToken
        // 0.6.13: the profile bottom sheet and the sleep-expiry
        // fade join the teardown explicitly — the dialog
        // outlived the activity before (a leaked window on
        // rotation), and the fade's posts kept landing in the
        // dead instance's handler.
        try {
            profileDialog?.dismiss()
        } catch (_: Exception) {
        }
        profileDialog = null
        sleepFadeOut?.let { handler.removeCallbacks(it) }
        sleepFadeOut = null
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(lyricsTicker)
        // 0.6.9: no spring, scroll animator or blur work outlives
        // the activity (the Springs registry is view-keyed, but
        // the morph spring's holder is not a view — cancel all of
        // them explicitly).
        npMorphSpring?.cancel()
        if (::content.isInitialized) Springs.cancel(content)
        if (::npArtwork.isInitialized) Springs.cancel(npArtwork)
        if (::npPlayButton.isInitialized) Springs.cancel(npPlayButton)
        if (::menuOverlay.isInitialized) {
            Springs.cancel(menuOverlay)
            Springs.cancel(menuPanel)
        }
        if (::queueOverlay.isInitialized) Springs.cancel(queueOverlay)
        if (::lyricsOverlay.isInitialized) Springs.cancel(lyricsOverlay)
        lyricsLineViews.forEach { Springs.cancel(it) }
        lyricsScrollAnim?.cancel()
        handler.removeCallbacks(chromeBlurRefresh)
        // 0.6.10: invalidate any blur still running on the pool —
        // its result must be recycled by the token check, never
        // applied to (or leaked into) a dead activity.
        chromeBlurToken++
        chromeBlurBmp?.recycle()
        chromeBlurBmp = null
        visualizerAnimator?.cancel()
        flushListened()
        handler.removeCallbacks(crossfadeTick)
        handler.removeCallbacks(sleepFadeStart)
        handler.removeCallbacks(sleepFadeTick)
        if (::eqController.isInitialized) eqController.release()
        discardGaplessPrep()
        discardMixPrep()
        if (myAnalysisListener != null && TrackAnalyzer.listener === myAnalysisListener) {
            TrackAnalyzer.listener = null
        }
        // Release EVERY player this instance created — the main
        // player, the crossfade partner, the ARMED GAPLESS PREP
        // and the fade-out source — through the process registry.
        // The pre-0.6.3 teardown released the first two by hand
        // and never touched fadeSource at all; the registry list
        // is written at creation time, so nothing can be missed.
        PlayerRegistry.releaseOwner(instanceId)
        outPlayer = null
        player = null
        fadeSource = null
        // End the bridge + service ONLY if they are still mine:
        // when a newer instance has already claimed the process,
        // its controls and its service are not mine to kill (a
        // stale destroy unplugging the live instance was the
        // other half of the split-brain).
        if (myControls != null && PlaybackBridge.controls === myControls) {
            PlaybackBridge.controls = null
        }
        if (myDlListener != null && Downloads.uiListener === myDlListener) {
            Downloads.uiListener = null
        }
        if (PlayerRegistry.isOwner(instanceId)) {
            PlaybackBridge.clearState()
            PlaybackService.stop(this)
        }
        executor.shutdownNow()
        playerExecutor.shutdownNow()
        lyricsExecutor.shutdownNow()
        statsExecutor.shutdownNow()
        gaplessExecutor.shutdownNow()
        fetchPool.shutdownNow()
        geminiExecutor.shutdownNow()
        super.onDestroy()
    }
}
