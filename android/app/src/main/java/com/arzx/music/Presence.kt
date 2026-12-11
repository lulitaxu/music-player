package com.arzx.music

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object Presence {
    const val DEFAULT_URL = "http://127.0.0.1:8799"
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile var privateSession: Boolean = false
        private set

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("presence", Context.MODE_PRIVATE)
            .getBoolean("enabled", false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", value)
            .apply()
    }

    fun bridgeUrl(context: Context): String =
        context.getSharedPreferences("presence", Context.MODE_PRIVATE)
            .getString("presence_url", DEFAULT_URL) ?: DEFAULT_URL

    fun setBridgeUrl(context: Context, value: String) {
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .putString("presence_url", value.trim().take(300).ifEmpty { DEFAULT_URL })
            .apply()
    }

    fun hasToken(context: Context): Boolean =
        !context.getSharedPreferences("presence", Context.MODE_PRIVATE)
            .getString("presence_token", "").isNullOrEmpty()

    fun setToken(context: Context, value: String) {
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .putString("presence_token", value.take(300))
            .apply()
    }

    fun serviceOn(context: Context, name: String): Boolean =
        context.getSharedPreferences("presence", Context.MODE_PRIVATE)
            .getBoolean("service_$name", true)

    fun setServiceOn(context: Context, name: String, value: Boolean) {
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .putBoolean("service_$name", value)
            .apply()
    }

    fun audience(context: Context): String =
        context.getSharedPreferences("presence", Context.MODE_PRIVATE)
            .getString("ig_audience", "followers") ?: "followers"

    fun setAudience(context: Context, value: String) {
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .putString("ig_audience", if (value == "close_friends") value else "followers")
            .apply()
    }

    private fun trackKey(track: Track?): String? =
        track?.let { it.title.trim().lowercase() + "|" + it.artist.trim().lowercase() }

    private fun suppressed(context: Context, track: Track?): Boolean {
        if (privateSession) return true
        val prefs = context.getSharedPreferences("presence", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() < prefs.getLong("hide_until_ms", 0L)) return true
        val hidden = prefs.getString("hidden_track_key", null)
        if (!hidden.isNullOrEmpty() && track != null) {
            if (trackKey(track) == hidden) return true
            prefs.edit().remove("hidden_track_key").apply()
        }
        return false
    }

    fun hide(context: Context, scope: String, track: Track?) {
        val prefs = context.getSharedPreferences("presence", Context.MODE_PRIVATE)
        when (scope) {
            "song" -> prefs.edit().putString("hidden_track_key", trackKey(track)).apply()
            "hour" -> prefs.edit()
                .putLong("hide_until_ms", System.currentTimeMillis() + 3600000L).apply()
            "session" -> privateSession = true
        }
        if (!enabled(context)) return
        val body = JSONObject()
        body.put("scope", scope)
        if (scope == "song" && track != null) {
            body.put("title", track.title)
            body.put("artist", track.artist)
        }
        send(context, "/hide", body)
    }

    fun unhide(context: Context) {
        privateSession = false
        context.getSharedPreferences("presence", Context.MODE_PRIVATE).edit()
            .remove("hide_until_ms")
            .remove("hidden_track_key")
            .apply()
        if (enabled(context)) send(context, "/unhide", JSONObject())
    }

    private fun endpoint(raw: String): String? {
        return try {
            val url = URL(raw.trim().ifEmpty { DEFAULT_URL })
            if (url.protocol != "http" && url.protocol != "https") return null
            if (!url.userInfo.isNullOrEmpty()) return null
            val path = if (url.path.isNullOrEmpty() || url.path == "/") "/now-playing" else url.path
            URL(url.protocol, url.host, url.port, path).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun send(context: Context, path: String, body: JSONObject) {
        val prefs = context.getSharedPreferences("presence", Context.MODE_PRIVATE)
        val base = endpoint(prefs.getString("presence_url", DEFAULT_URL) ?: DEFAULT_URL) ?: return
        val target = try {
            val url = URL(base)
            URL(url.protocol, url.host, url.port, path).toString()
        } catch (_: Exception) {
            return
        }
        val token = prefs.getString("presence_token", "") ?: ""
        val payload = body.toString().toByteArray(Charsets.UTF_8)
        executor.execute {
            try {
                val conn = URL(target).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                if (token.isNotEmpty()) conn.setRequestProperty("X-Presence-Token", token)
                conn.outputStream.use { it.write(payload) }
                conn.responseCode
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun post(context: Context, type: String, track: Track?) {
        if (!enabled(context)) return
        if (type == "playing" && suppressed(context, track)) return
        val body = JSONObject()
        body.put("type", type)
        body.put("source", "android")
        val services = JSONObject()
        services.put("discord", serviceOn(context, "discord"))
        services.put("instagram", serviceOn(context, "instagram"))
        services.put("lastfm", serviceOn(context, "lastfm"))
        body.put("services", services)
        body.put("ig_audience", audience(context))
        if (track != null) {
            body.put("title", track.title.take(300))
            body.put("artist", track.artist.take(300))
            body.put("album", (track.album ?: "").take(300))
            val art = track.artworkLarge ?: track.artworkSmall
            if (!art.isNullOrEmpty() && (art.startsWith("https://") || art.startsWith("http://"))) {
                body.put("cover_url", art.take(1000))
            }
            body.put("started_at", System.currentTimeMillis() / 1000.0)
            body.put("duration_ms", maxOf(0, track.duration) * 1000)
        }
        send(context, "/now-playing", body)
    }
}
