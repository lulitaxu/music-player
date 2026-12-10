package com.arzx.music

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object ArtworkHeal {
    private val tried = HashSet<String>()
    private val pending = AtomicInteger(0)
    private val executor = Executors.newSingleThreadExecutor()
    private val idShape = Regex("^[A-Za-z0-9_-]{11}$")

    @Volatile
    var healedListener: ((Track) -> Unit)? = null

    fun maybeHeal(ctx: Context, failedUrl: String, onHealed: (Track) -> Unit) {
        if (pending.get() >= 32) return
        val appCtx = ctx.applicationContext
        pending.incrementAndGet()
        executor.execute {
            try {
                heal(appCtx, failedUrl)?.let { fresh ->
                    try {
                        healedListener?.invoke(fresh)
                    } catch (_: Throwable) {
                    }
                    onHealed(fresh)
                }
            } catch (_: Throwable) {
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    private fun storedTrackFor(ctx: Context, failedUrl: String): Track? {
        val pools = ArrayList<Track>()
        pools += Favorites.liked(ctx)
        pools += Playlists.all(ctx).flatMap { it.tracks }
        pools += PlayHistory.events(ctx).map { it.first }
        pools += Downloads.entries(ctx).map { it.track }
        return pools.firstOrNull { track ->
            track.source == SOURCE_YOUTUBE &&
                idShape.matches(track.id) &&
                (track.artworkSmall == failedUrl || track.artworkLarge == failedUrl)
        }
    }

    private fun heal(ctx: Context, failedUrl: String): Track? {
        val stored = storedTrackFor(ctx, failedUrl) ?: return null
        synchronized(tried) {
            if (!tried.add(stored.id)) return null
        }
        val query = "${stored.title} ${stored.artist}".trim()
        if (query.isEmpty()) return null
        val fresh = try {
            YoutubeSource.searchSongs(query, 20).tracks.firstOrNull { it.id == stored.id }
        } catch (_: Throwable) {
            null
        } ?: return null
        if (fresh.artworkSmall == null && fresh.artworkLarge == null) return null
        if (fresh.artworkSmall == stored.artworkSmall &&
            fresh.artworkLarge == stored.artworkLarge
        ) {
            return null
        }
        val healed = stored.copy(
            artworkSmall = ArtworkLoader.sized(fresh.artworkSmall, 226) ?: stored.artworkSmall,
            artworkLarge = ArtworkLoader.sized(fresh.artworkLarge ?: fresh.artworkSmall, 1080)
                ?: stored.artworkLarge
        )
        Favorites.replaceArtwork(ctx, healed)
        Playlists.replaceArtwork(ctx, healed)
        PlayHistory.replaceArtwork(ctx, healed)
        Downloads.replaceArtwork(ctx, healed)
        return healed
    }
}
