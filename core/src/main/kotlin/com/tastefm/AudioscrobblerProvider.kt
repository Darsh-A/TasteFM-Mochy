package com.tastefm

import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleHost
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

/**
 * Audioscrobbler 2.0 backend supporting both Last.fm and Libre.fm.
 */
class AudioscrobblerProvider(
    override val service: TasteService,
    private val hostProvider: () -> ModuleHost?,
    private val apiBaseUrl: String = if (service == TasteService.LIBREFM) DEFAULT_LIBREFM_BASE else DEFAULT_LASTFM_BASE,
) : TasteProvider {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val trackTagCache = ConcurrentHashMap<String, List<TasteTag>>()
    private val artistTagCache = ConcurrentHashMap<String, List<TasteTag>>()
    private val httpCache = CoalescingHttpCache<JsonObject>(
        maxEntries = 192,
        positiveTtlMs = 180_000L,
        negativeTtlMs = 45_000L,
    )
    private val requestGate = Semaphore(4)

    @Volatile
    private var apiKey: String = ""

    @Volatile
    var lastError: String? = null
        private set

    override fun configure(username: String, apiKey: String) {
        this.apiKey = apiKey.trim()
        this.lastError = null
    }

    override fun clearCaches() {
        trackTagCache.clear()
        artistTagCache.clear()
        httpCache.clear()
    }

    override suspend fun getUserProfile(username: String): TasteUserProfile? {
        val root = call("user.getinfo", mapOf("user" to username)) ?: return null
        val user = root["user"]?.asObj() ?: return null
        val name = user.str("name") ?: return null
        return TasteUserProfile(
            username = name,
            displayName = user.str("realname")?.takeIf { it.isNotBlank() } ?: name,
            profileUrl = user.str("url"),
            avatarUrl = extractImage(user["image"]),
            country = user.str("country")?.takeIf { it.isNotBlank() },
            playcount = user.str("playcount")?.toLongOrNull(),
        )
    }

    override suspend fun getTopTracks(username: String, timeRange: String, limit: Int): List<TasteTrack> {
        val period = when (timeRange) {
            "short_term" -> "1month"
            "medium_term" -> "6month"
            "long_term" -> "overall"
            else -> "1month"
        }
        val root = call(
            "user.gettoptracks",
            mapOf("user" to username, "period" to period, "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["toptracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    override suspend fun getTopArtists(username: String, timeRange: String, limit: Int): List<TasteArtist> {
        val period = when (timeRange) {
            "short_term" -> "1month"
            "medium_term" -> "6month"
            "long_term" -> "overall"
            else -> "1month"
        }
        val root = call(
            "user.gettopartists",
            mapOf("user" to username, "period" to period, "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["topartists"]?.asObj()?.get("artist")?.asList() ?: return emptyList()
        return items.mapNotNull { parseArtist(it) }
    }

    override suspend fun getRecentTracks(username: String, limit: Int): List<TasteTrack> {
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
            TasteTrack(
                title = title,
                artist = artist,
                album = album,
                artworkUrl = extractImage(obj["image"]),
                url = obj.str("url"),
                playedAtMs = uts,
            )
        }
    }

    override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int): List<TasteTrack> {
        val root = call(
            "track.getsimilar",
            mapOf("artist" to artist, "track" to track, "autocorrect" to "1", "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["similartracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int): List<TasteArtist> {
        val root = call(
            "artist.getsimilar",
            mapOf("artist" to artist, "autocorrect" to "1", "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["similarartists"]?.asObj()?.get("artist")?.asList() ?: return emptyList()
        return items.mapNotNull { parseArtist(it) }
    }

    override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int): List<TasteTrack> {
        val root = call(
            "artist.gettoptracks",
            mapOf("artist" to artist, "autocorrect" to "1", "limit" to limit.toString()),
        ) ?: return emptyList()
        val items = root["toptracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it, fallbackArtist = artist) }
    }

    override suspend fun getTrackTags(artist: String, track: String, mbid: String?): List<TasteTag> {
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

    override suspend fun getArtistTags(artist: String, mbid: String?): List<TasteTag> {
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

    override suspend fun getLovedTracks(username: String, limit: Int): List<TasteTrack> {
        val root = call(
            "user.getlovedtracks",
            mapOf("user" to username, "limit" to limit.coerceIn(1, 50).toString()),
        ) ?: return emptyList()
        val items = root["lovedtracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    override suspend fun getTracksByTags(
        tags: List<String>,
        popBegin: Int,
        popEnd: Int,
        limit: Int,
    ): List<TasteTrack> {
        val cleaned = tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(3)
        if (cleaned.isEmpty()) return emptyList()
        val page = if (popBegin < 35) "2" else "1"
        val perTagLimit = ((limit / cleaned.size) + 4).coerceIn(5, 16)
        val perTagLists = coroutineScope {
            cleaned.map { tag ->
                async {
                    val root = call(
                        "tag.gettoptracks",
                        mapOf("tag" to tag, "limit" to perTagLimit.toString(), "page" to page),
                    )
                    val items = root?.get("tracks")?.asObj()?.get("track")?.asList().orEmpty()
                    items.mapNotNull { el ->
                        parseTrack(el)?.copy(tags = listOf(TasteTag(tag, 80)))
                    }
                }
            }.awaitAll()
        }
        val interleaved = mutableListOf<TasteTrack>()
        val maxLen = perTagLists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (list in perTagLists) {
                list.getOrNull(i)?.let { interleaved += it }
            }
        }
        return interleaved.distinctBy { "${it.artist.lowercase()}|${it.title.lowercase()}" }.take(limit)
    }

    override suspend fun getChartTopTracks(limit: Int): List<TasteTrack> {
        val root = call("chart.gettoptracks", mapOf("limit" to limit.toString())) ?: return emptyList()
        val items = root["tracks"]?.asObj()?.get("track")?.asList() ?: return emptyList()
        return items.mapNotNull { parseTrack(it) }
    }

    private suspend fun call(method: String, params: Map<String, String>): JsonObject? {
        val host = hostProvider() ?: return null
        val key = apiKey.ifBlank {
            if (service == TasteService.LIBREFM) "tastefm" else return null
        }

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
        val cacheKey = "$method|$query"
        return httpCache.getOrFetch(cacheKey) {
            repeat(2) { attempt ->
                val response = requestGate.withPermit {
                    runCatching {
                        host.http(HttpRequest(url = apiBaseUrl + query, method = "GET"))
                    }.getOrElse { err ->
                        lastError = "HTTP error ($method): ${err.message}"
                        host.log("${service.label} ${lastError}")
                        return@getOrFetch null
                    }
                }
                if (response.code == 429 && attempt == 0) {
                    delay(450)
                    return@repeat
                }
                if (!response.ok) {
                    val apiMsg = runCatching {
                        json.parseToJsonElement(response.text).jsonObject.str("message")
                    }.getOrNull()
                    lastError = "HTTP ${response.code} ($method)${apiMsg?.let { ": $it" }.orEmpty()}"
                    host.log("${service.label} $lastError")
                    return@getOrFetch null
                }
                val root = runCatching { json.parseToJsonElement(response.text).jsonObject }.getOrNull() ?: run {
                    lastError = "Invalid JSON from ${service.label} ($method)"
                    return@getOrFetch null
                }
                if (root.containsKey("error")) {
                    val errCode = root["error"]?.jsonPrimitive?.intOrNull
                    if (errCode == 29 && attempt == 0) {
                        delay(450)
                        return@repeat
                    }
                    val msg = root.str("message") ?: "${service.label} error ${root["error"]}"
                    lastError = "${service.label} error ${errCode ?: ""}: $msg".trim()
                    host.log("${service.label} API error ($method): $msg")
                    return@getOrFetch null
                }
                lastError = null
                return@getOrFetch root
            }
            null
        }
    }

    private fun parseTrack(element: JsonElement, fallbackArtist: String? = null): TasteTrack? {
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
            if (sec > 10_000L) sec else sec * 1000L
        }
        return TasteTrack(
            title = title,
            artist = artist,
            durationMs = durationMs,
            artworkUrl = extractImage(obj["image"]),
            url = obj.str("url"),
        )
    }

    private fun parseArtist(element: JsonElement): TasteArtist? {
        val obj = element.asObj() ?: return null
        val name = obj.str("name") ?: return null
        return TasteArtist(
            name = name,
            url = obj.str("url"),
            artworkUrl = extractImage(obj["image"]),
        )
    }

    private fun parseTags(items: List<JsonElement>?): List<TasteTag> {
        if (items.isNullOrEmpty()) return emptyList()
        return items.mapNotNull { element ->
            val obj = element.asObj() ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val count = obj["count"]?.let {
                runCatching { it.jsonPrimitive.intOrNull ?: it.jsonPrimitive.contentOrNull?.toIntOrNull() }.getOrNull()
            } ?: 0
            TasteTag(name = name, count = count)
        }
    }

    private fun extractImage(element: JsonElement?): String? {
        val arr = element as? JsonArray ?: return null
        val preferredSizes = listOf("extralarge", "large", "medium", "small")
        for (size in preferredSizes) {
            val match = arr.firstOrNull { (it as? JsonObject)?.str("size") == size } as? JsonObject
            val url = match?.str("#text")?.takeIf { it.isNotBlank() && !isPlaceholder(it) }
            if (url != null) return url
        }
        return arr.lastOrNull()?.asObj()?.str("#text")?.takeIf { it.isNotBlank() && !isPlaceholder(it) }
    }

    private fun isPlaceholder(url: String): Boolean =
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
        const val DEFAULT_LASTFM_BASE = "https://ws.audioscrobbler.com/2.0/"
        const val DEFAULT_LIBREFM_BASE = "https://libre.fm/2.0/"
        private const val MAX_TAG_CACHE = 512
    }
}
