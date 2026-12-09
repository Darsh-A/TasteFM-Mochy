package com.mochyy.mochyfm

import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleHost
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class LastFmUserInfo(
    val name: String,
    val realName: String? = null,
    val url: String? = null,
    val avatarUrl: String? = null,
    val country: String? = null,
    val playcount: Long? = null,
)

data class LastFmTrack(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val url: String? = null,
    val playedAtMs: Long? = null,
    val matchScore: Double? = null,
)

data class LastFmArtist(
    val name: String,
    val url: String? = null,
    val artworkUrl: String? = null,
)

data class LastFmTag(
    val name: String,
    val count: Int = 0,
)

/**
 * Lightweight Last.fm Web Services 2.0 client routed through Mochy's [ModuleHost.http]
 * so Mochy's proxy, DNS, and IP-version settings apply automatically.
 */
class LastFmClient(
    private val hostProvider: () -> ModuleHost?,
    private val apiBaseUrl: String = DEFAULT_API_BASE,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val trackTagCache = ConcurrentHashMap<String, List<LastFmTag>>()
    private val artistTagCache = ConcurrentHashMap<String, List<LastFmTag>>()

    @Volatile
    var apiKey: String = ""

    fun clearCaches() {
        trackTagCache.clear()
        artistTagCache.clear()
    }

    fun getUserInfo(username: String): LastFmUserInfo? {
        val root = call("user.getinfo", mapOf("user" to username)) ?: return null
        val user = root["user"]?.asObj() ?: return null
        val name = user.str("name") ?: return null
        return LastFmUserInfo(
            name = name,
            realName = user.str("realname")?.takeIf { it.isNotBlank() },
            url = user.str("url"),
            avatarUrl = extractImage(user["image"]),
            country = user.str("country")?.takeIf { it.isNotBlank() },
            playcount = user.str("playcount")?.toLongOrNull(),
        )
    }

    fun getUserTopTracks(username: String, period: String = "1month", limit: Int = 25): List<LastFmTrack> {
        val root = call(
            "user.gettoptracks",
            mapOf("user" to username, "period" to period, "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["toptracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    fun getUserTopArtists(username: String, period: String = "1month", limit: Int = 20): List<LastFmArtist> {
        val root = call(
            "user.gettopartists",
            mapOf("user" to username, "period" to period, "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["topartists"]?.asObj()?.get("artist")?.asList() ?: return emptyList()
        return items.mapNotNull { parseArtist(it) }
    }

    fun getUserRecentTracks(username: String, limit: Int = 30): List<LastFmTrack> {
        val root = call(
            "user.getrecenttracks",
            mapOf("user" to username, "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["recenttracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { element ->
            val obj = element.asObj() ?: return@mapNotNull null
            val title = obj.str("name") ?: return@mapNotNull null
            val artist = obj["artist"]?.asObj()?.str("#text")
                ?: obj["artist"]?.asObj()?.str("name")
                ?: obj.str("artist")
                ?: return@mapNotNull null
            val album = obj["album"]?.asObj()?.str("#text")?.takeIf { it.isNotBlank() }
            val uts = obj["date"]?.asObj()?.str("uts")?.toLongOrNull()?.times(1000L)
            LastFmTrack(
                title = title,
                artist = artist,
                album = album,
                artworkUrl = extractImage(obj["image"]),
                url = obj.str("url"),
                playedAtMs = uts,
            )
        }
    }

    fun getSimilarTracks(artist: String, track: String, limit: Int = 25): List<LastFmTrack> {
        val root = call(
            "track.getsimilar",
            mapOf(
                "artist" to artist,
                "track" to track,
                "autocorrect" to "1",
                "limit" to limit.toString(),
            ),
        ) ?: return emptyList()
        val items = root["similartracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    fun getSimilarArtists(artist: String, limit: Int = 10): List<LastFmArtist> {
        val root = call(
            "artist.getsimilar",
            mapOf(
                "artist" to artist,
                "autocorrect" to "1",
                "limit" to limit.toString(),
            ),
        ) ?: return emptyList()
        val items = root["similarartists"]?.asObj()?.get("artist")?.asList() ?: return emptyList()
        return items.mapNotNull { parseArtist(it) }
    }

    fun getArtistTopTracks(artist: String, limit: Int = 10): List<LastFmTrack> {
        val root = call(
            "artist.gettoptracks",
            mapOf(
                "artist" to artist,
                "autocorrect" to "1",
                "limit" to limit.toString(),
            ),
        ) ?: return emptyList()
        val items = root["toptracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it, fallbackArtist = artist) }
    }

    fun getTrackTopTags(artist: String, track: String): List<LastFmTag> {
        val key = "${artist.trim().lowercase()}|${track.trim().lowercase()}"
        trackTagCache[key]?.let { return it }
        val root = call(
            "track.gettoptags",
            mapOf("artist" to artist, "track" to track, "autocorrect" to "1"),
        ) ?: return emptyList()
        val tags = parseTags(root["toptags"]?.asObj()?.get("tag")?.asList())
        if (trackTagCache.size >= MAX_TAG_CACHE) trackTagCache.clear()
        trackTagCache[key] = tags
        return tags
    }

    fun getArtistTopTags(artist: String): List<LastFmTag> {
        val key = artist.trim().lowercase()
        artistTagCache[key]?.let { return it }
        val root = call(
            "artist.gettoptags",
            mapOf("artist" to artist, "autocorrect" to "1"),
        ) ?: return emptyList()
        val tags = parseTags(root["toptags"]?.asObj()?.get("tag")?.asList())
        if (artistTagCache.size >= MAX_TAG_CACHE) artistTagCache.clear()
        artistTagCache[key] = tags
        return tags
    }

    fun getChartTopTracks(limit: Int = 20): List<LastFmTrack> {
        val root = call("chart.gettoptracks", mapOf("limit" to limit.toString())) ?: return emptyList()
        val items = root["tracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    private fun call(method: String, params: Map<String, String>): JsonObject? {
        val host = hostProvider() ?: return null
        val key = apiKey.trim()
        if (key.isEmpty()) return null

        val query = buildString {
            append("?method=").append(encode(method))
            append("&api_key=").append(encode(key))
            append("&format=json")
            params.forEach { (k, v) ->
                if (v.isNotBlank()) {
                    append('&').append(encode(k)).append('=').append(encode(v))
                }
            }
        }
        val response = runCatching {
            host.http(HttpRequest(url = apiBaseUrl + query, method = "GET"))
        }.getOrElse { err ->
            host.log("Last.fm HTTP error ($method): ${err.message}")
            return null
        }
        if (!response.ok) {
            host.log("Last.fm HTTP ${response.code} for $method")
            return null
        }
        val root = runCatching { json.parseToJsonElement(response.text).jsonObject }.getOrNull() ?: return null
        if (root.containsKey("error")) {
            val msg = root.str("message") ?: "Last.fm error ${root["error"]}"
            host.log("Last.fm API error ($method): $msg")
            return null
        }
        return root
    }

    private fun parseTrack(element: JsonElement, fallbackArtist: String? = null): LastFmTrack? {
        val obj = element.asObj() ?: return null
        val title = obj.str("name") ?: return null
        val artist = obj["artist"]?.asObj()?.str("name")
            ?: obj["artist"]?.asObj()?.str("#text")
            ?: obj.str("artist")
            ?: fallbackArtist
            ?: return null
        val durationSec = obj.str("duration")?.toLongOrNull()
            ?: obj["duration"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
        val durationMs = durationSec?.takeIf { it > 0 }?.let { sec ->
            // Last.fm sometimes returns ms (> 36000) or seconds
            if (sec > 10_000L) sec else sec * 1000L
        }
        val matchScore = obj.str("match")?.toDoubleOrNull()
            ?: obj["match"]?.let { runCatching { it.jsonPrimitive.contentOrNull?.toDoubleOrNull() }.getOrNull() }
        return LastFmTrack(
            title = title,
            artist = artist,
            durationMs = durationMs,
            artworkUrl = extractImage(obj["image"]),
            url = obj.str("url"),
            matchScore = matchScore,
        )
    }

    private fun parseArtist(element: JsonElement): LastFmArtist? {
        val obj = element.asObj() ?: return null
        val name = obj.str("name") ?: return null
        return LastFmArtist(
            name = name,
            url = obj.str("url"),
            artworkUrl = extractImage(obj["image"]),
        )
    }

    private fun parseTags(items: List<JsonElement>?): List<LastFmTag> {
        if (items.isNullOrEmpty()) return emptyList()
        return items.mapNotNull { element ->
            val obj = element.asObj() ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val count = obj["count"]?.let {
                runCatching { it.jsonPrimitive.intOrNull ?: it.jsonPrimitive.contentOrNull?.toIntOrNull() }.getOrNull()
            } ?: 0
            LastFmTag(name = name, count = count)
        }
    }

    private fun extractImage(element: JsonElement?): String? {
        val arr = element as? JsonArray ?: return null
        val preferredSizes = listOf("extralarge", "large", "medium", "small")
        for (size in preferredSizes) {
            val match = arr.firstOrNull { (it as? JsonObject)?.str("size") == size } as? JsonObject
            val url = match?.str("#text")?.takeIf { it.isNotBlank() && !isLastFmPlaceholder(it) }
            if (url != null) return url
        }
        return arr.lastOrNull()?.asObj()?.str("#text")?.takeIf { it.isNotBlank() && !isLastFmPlaceholder(it) }
    }

    private fun isLastFmPlaceholder(url: String): Boolean =
        url.contains("2a96cbd8b46e442fc41c2b86b821562f")

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun JsonElement.asObj(): JsonObject? = this as? JsonObject

    private fun JsonElement.asList(): List<JsonElement> = when (this) {
        is JsonArray -> this
        is JsonObject -> listOf(this)
        else -> emptyList()
    }

    private fun JsonObject.str(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()?.takeIf { it.isNotBlank() }

    companion object {
        const val DEFAULT_API_BASE = "https://ws.audioscrobbler.com/2.0/"
        private const val MAX_TAG_CACHE = 512
    }
}
