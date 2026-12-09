package com.tastefm

import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleHost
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
 * ListenBrainz + MusicBrainz taste backend.
 * Works free with just a username (and supports an optional ListenBrainz user token for
 * authenticated popularity & metadata lookup endpoints). Automatically derives top tracks/artists
 * from recent listens when ListenBrainz's batch stats/CF jobs haven't run yet (HTTP 204).
 */
class ListenBrainzProvider(
    private val hostProvider: () -> ModuleHost?,
    private val apiBaseUrl: String = DEFAULT_LB_API_BASE,
    private val labsBaseUrl: String = DEFAULT_LB_LABS_BASE,
    private val mbBaseUrl: String = DEFAULT_MB_API_BASE,
) : TasteProvider {

    override val service: TasteService = TasteService.LISTENBRAINZ

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val trackTagCache = ConcurrentHashMap<String, List<TasteTag>>()
    private val artistTagCache = ConcurrentHashMap<String, List<TasteTag>>()
    private val mbidLookupCache = ConcurrentHashMap<String, Pair<String?, String?>>()
    private val responseCache = ConcurrentHashMap<String, Pair<Long, JsonElement>>()
    private val requestGate = Semaphore(3)

    @Volatile
    private var userToken: String = ""

    override fun configure(username: String, apiKey: String) {
        this.userToken = apiKey.trim()
    }

    override fun clearCaches() {
        trackTagCache.clear()
        artistTagCache.clear()
        mbidLookupCache.clear()
        responseCache.clear()
    }

    override suspend fun getUserProfile(username: String): TasteUserProfile? {
        val root = getJson("$apiBaseUrl/1/user/${encode(username)}/listen-count") ?: return null
        val count = root["payload"]?.asObj()?.get("count")?.jsonPrimitive?.longOrNull
        return TasteUserProfile(
            username = username,
            displayName = username,
            profileUrl = "https://listenbrainz.org/user/${encode(username)}",
            playcount = count,
        )
    }

    override suspend fun getTopTracks(username: String, timeRange: String, limit: Int): List<TasteTrack> {
        val range = when (timeRange) {
            "short_term" -> "month"
            "medium_term" -> "half_yearly"
            "long_term" -> "all_time"
            else -> "month"
        }
        val root = getJson("$apiBaseUrl/1/stats/user/${encode(username)}/recordings?range=$range&count=$limit")
        val recordings = root?.get("payload")?.asObj()?.get("recordings")?.asList().orEmpty()
        val parsed = recordings.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val title = obj.str("track_name") ?: return@mapNotNull null
            val artist = obj.str("artist_name") ?: return@mapNotNull null
            val releaseMbid = obj.str("caa_release_mbid")
            val artistMbid = obj["artist_mbids"]?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
            TasteTrack(
                title = title,
                artist = artist,
                album = obj.str("release_name"),
                artworkUrl = releaseMbid?.let { "https://coverartarchive.org/release/$it/front-500" },
                recordingMbid = obj.str("recording_mbid"),
                artistMbid = artistMbid,
                url = obj.str("recording_mbid")?.let { "https://listenbrainz.org/recording/$it" },
            )
        }
        if (parsed.isNotEmpty()) return parsed

        // Fallback for newly-created/imported accounts whose batch stats still return HTTP 204
        val recent = getRecentTracks(username, limit = 100)
        return recent
            .groupBy { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }
            .values
            .sortedByDescending { it.size }
            .take(limit)
            .map { group -> group.firstOrNull { !it.recordingMbid.isNullOrBlank() } ?: group.first() }
    }

    override suspend fun getTopArtists(username: String, timeRange: String, limit: Int): List<TasteArtist> {
        val range = when (timeRange) {
            "short_term" -> "month"
            "medium_term" -> "half_yearly"
            "long_term" -> "all_time"
            else -> "month"
        }
        val root = getJson("$apiBaseUrl/1/stats/user/${encode(username)}/artists?range=$range&count=$limit")
        val artists = root?.get("payload")?.asObj()?.get("artists")?.asList().orEmpty()
        val parsed = artists.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("artist_name") ?: return@mapNotNull null
            val mbid = obj.str("artist_mbid")
            TasteArtist(
                name = name,
                mbid = mbid,
                url = mbid?.let { "https://listenbrainz.org/artist/$it" },
            )
        }
        if (parsed.isNotEmpty()) return parsed

        // Fallback for newly-created/imported accounts whose batch stats still return HTTP 204
        val recent = getRecentTracks(username, limit = 100)
        return recent
            .groupBy { it.artist.trim().lowercase() }
            .values
            .sortedByDescending { it.size }
            .take(limit)
            .map { group ->
                val sample = group.firstOrNull { !it.artistMbid.isNullOrBlank() } ?: group.first()
                TasteArtist(
                    name = sample.artist,
                    mbid = sample.artistMbid,
                    artworkUrl = sample.artworkUrl,
                    url = sample.artistMbid?.let { "https://listenbrainz.org/artist/$it" },
                )
            }
    }

    override suspend fun getRecentTracks(username: String, limit: Int): List<TasteTrack> {
        val root = getJson("$apiBaseUrl/1/user/${encode(username)}/listens?count=$limit")
            ?: return emptyList()
        val listens = root["payload"]?.asObj()?.get("listens")?.asList() ?: return emptyList()
        return listens.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val meta = obj["track_metadata"]?.asObj() ?: return@mapNotNull null
            val title = meta.str("track_name") ?: return@mapNotNull null
            val artist = meta.str("artist_name") ?: return@mapNotNull null
            val addInfo = meta["additional_info"]?.asObj()
            val mbidMap = meta["mbid_mapping"]?.asObj()
            val recMbid = addInfo?.str("recording_mbid") ?: mbidMap?.str("recording_mbid")
            val artMbid = addInfo?.get("artist_mbids")?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?: mbidMap?.get("artist_mbids")?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?: addInfo?.str("lastfm_artist_mbid")
            val releaseMbid = mbidMap?.str("caa_release_mbid") ?: addInfo?.str("release_mbid")
            val durationMs = addInfo?.get("duration_ms")?.jsonPrimitive?.longOrNull
            val playedAtMs = obj["listened_at"]?.jsonPrimitive?.longOrNull?.times(1000L)
            TasteTrack(
                title = title,
                artist = artist,
                album = meta.str("release_name"),
                durationMs = durationMs,
                artworkUrl = releaseMbid?.let { "https://coverartarchive.org/release/$it/front-500" },
                playedAtMs = playedAtMs,
                recordingMbid = recMbid,
                artistMbid = artMbid,
                url = recMbid?.let { "https://listenbrainz.org/recording/$it" },
            )
        }
    }

    override suspend fun getPersonalizedRecommendations(username: String, limit: Int): List<TasteTrack> {
        val root = getJson("$apiBaseUrl/1/cf/recommendation/user/${encode(username)}/recording?count=${limit.coerceAtMost(50)}")
            ?: return emptyList()
        val mbids = root["payload"]?.asObj()?.get("mbids")?.asList()
            ?.mapNotNull { it.asObj()?.str("recording_mbid") }
            .orEmpty()
        if (mbids.isEmpty()) return emptyList()
        return resolveRecordingsByMbid(mbids.take(20))
    }

    override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int): List<TasteTrack> {
        val (resolvedRecMbid, resolvedArtMbid) = if (mbid != null) (mbid to null) else resolveMbids(artist, track)
        if (resolvedRecMbid != null) {
            val simArray = getJsonArray(
                "$labsBaseUrl/similar-recordings/json?recording_mbids=${encode(resolvedRecMbid)}&algorithm=$SIMILAR_RECORDINGS_ALGORITHM",
            )
            val parsed = simArray.orEmpty().mapNotNull { el ->
                val obj = el.asObj() ?: return@mapNotNull null
                val recMbid = obj.str("recording_mbid") ?: return@mapNotNull null
                if (recMbid == resolvedRecMbid) return@mapNotNull null
                val title = obj.str("recording_name") ?: return@mapNotNull null
                val artistName = obj.str("artist_credit_name") ?: return@mapNotNull null
                val caaRelease = obj.str("caa_release_mbid")
                val artMbid = obj["artist_credit_mbids"]?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
                TasteTrack(
                    title = title,
                    artist = artistName,
                    album = obj.str("release_name"),
                    artworkUrl = caaRelease?.let { "https://coverartarchive.org/release/$it/front-500" },
                    recordingMbid = recMbid,
                    artistMbid = artMbid,
                    url = "https://listenbrainz.org/recording/$recMbid",
                )
            }.take(limit)
            if (parsed.isNotEmpty()) return parsed
        }
        return getArtistTopTracks(artist, mbid = resolvedArtMbid, limit = limit)
    }

    override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int): List<TasteArtist> {
        val artistMbid = mbid ?: resolveArtistMbid(artist) ?: return emptyList()
        val simArray = getJsonArray(
            "$labsBaseUrl/similar-artists/json?artist_mbids=${encode(artistMbid)}&algorithm=$SIMILAR_ARTISTS_ALGORITHM",
        ) ?: return emptyList()
        return simArray.take(limit).mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("name") ?: obj.str("artist_name") ?: return@mapNotNull null
            val simMbid = obj.str("artist_mbid") ?: obj.str("mbid")
            if (simMbid == artistMbid) return@mapNotNull null
            TasteArtist(name = name, mbid = simMbid, url = simMbid?.let { "https://listenbrainz.org/artist/$it" })
        }
    }

    override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int): List<TasteTrack> {
        val artistMbid = mbid ?: resolveArtistMbid(artist)
        if (artistMbid != null && userToken.isNotEmpty()) {
            val popular = getJsonArray(
                "$apiBaseUrl/1/popularity/top-recordings-for-artist/${encode(artistMbid)}",
                useAuth = true,
            )
            val parsed = popular.orEmpty().take(limit).mapNotNull { el ->
                val obj = el.asObj() ?: return@mapNotNull null
                val title = obj.str("recording_name") ?: obj.str("name") ?: return@mapNotNull null
                val recMbid = obj.str("recording_mbid")
                val caaRelease = obj.str("caa_release_mbid")
                val tags = parseInlineTags(obj["tags"]?.asList())
                TasteTrack(
                    title = title,
                    artist = obj.str("artist_name") ?: artist,
                    album = obj.str("release_name"),
                    durationMs = obj["length"]?.jsonPrimitive?.longOrNull,
                    artworkUrl = caaRelease?.let { "https://coverartarchive.org/release/$it/front-500" },
                    recordingMbid = recMbid,
                    artistMbid = artistMbid,
                    tags = tags,
                    url = recMbid?.let { "https://listenbrainz.org/recording/$it" },
                )
            }
            if (parsed.isNotEmpty()) return parsed
        }

        // Public MusicBrainz fallback search by artist (or artist MBID)
        val query = if (artistMbid != null) "arid:${encode(artistMbid)}" else "artist:${encode("\"$artist\"")}"
        val mbRoot = getJson("$mbBaseUrl/recording/?query=$query&fmt=json&limit=$limit")
            ?: return emptyList()
        val recs = mbRoot["recordings"]?.asList() ?: return emptyList()
        return recs.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val title = obj.str("title") ?: return@mapNotNull null
            val recMbid = obj.str("id")
            TasteTrack(
                title = title,
                artist = artist,
                durationMs = obj["length"]?.jsonPrimitive?.longOrNull,
                recordingMbid = recMbid,
                artistMbid = artistMbid,
                url = recMbid?.let { "https://listenbrainz.org/recording/$it" },
            )
        }
    }

    override suspend fun getTrackTags(artist: String, track: String, mbid: String?): List<TasteTag> {
        val key = "${artist.trim().lowercase()}|${track.trim().lowercase()}"
        trackTagCache[key]?.let { return it }
        val recMbid = mbid ?: resolveMbids(artist, track).first
        if (recMbid != null) {
            val resolved = resolveRecordingsByMbid(listOf(recMbid))
            val tags = resolved.firstOrNull()?.tags.orEmpty()
            if (tags.isNotEmpty()) {
                if (trackTagCache.size >= MAX_TAG_CACHE) trackTagCache.clear()
                trackTagCache[key] = tags
                return tags
            }
        }
        return emptyList()
    }

    override suspend fun getArtistTags(artist: String, mbid: String?): List<TasteTag> {
        val key = artist.trim().lowercase()
        artistTagCache[key]?.let { return it }
        val resolvedMbid = mbid ?: resolveArtistMbid(artist) ?: return emptyList()
        val root = getJson("$mbBaseUrl/artist/$resolvedMbid?inc=tags&fmt=json") ?: return emptyList()
        val tags = root["tags"]?.asList().orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("name") ?: return@mapNotNull null
            val count = obj["count"]?.jsonPrimitive?.intOrNull ?: 0
            TasteTag(name = name, count = (count * 20).coerceAtLeast(25))
        }
        if (artistTagCache.size >= MAX_TAG_CACHE) artistTagCache.clear()
        artistTagCache[key] = tags
        return tags
    }

    private suspend fun resolveRecordingsByMbid(mbids: List<String>): List<TasteTrack> {
        if (mbids.isEmpty()) return emptyList()
        val joined = mbids.joinToString(",")
        val root = getJson("$apiBaseUrl/1/metadata/recording/?recording_mbids=$joined&inc=artist+tag+release")
            ?: return emptyList()
        return mbids.mapNotNull { id ->
            val entry = root[id]?.asObj() ?: return@mapNotNull null
            val rec = entry["recording"]?.asObj() ?: return@mapNotNull null
            val artistObj = entry["artist"]?.asObj()
            val releaseObj = entry["release"]?.asObj()
            val title = rec.str("name") ?: return@mapNotNull null
            val artistName = artistObj?.str("name") ?: return@mapNotNull null
            val artistMbid = artistObj["artists"]?.asList()?.firstOrNull()?.asObj()?.str("artist_mbid")
            val caaRelease = releaseObj?.str("caa_release_mbid")
            val tags = extractTagsFromMetadata(entry["tag"]?.asObj())
            TasteTrack(
                title = title,
                artist = artistName,
                album = releaseObj?.str("name"),
                durationMs = rec["length"]?.jsonPrimitive?.longOrNull,
                artworkUrl = caaRelease?.let { "https://coverartarchive.org/release/$it/front-500" },
                recordingMbid = id,
                artistMbid = artistMbid,
                tags = tags,
                url = "https://listenbrainz.org/recording/$id",
            )
        }
    }

    private fun parseInlineTags(items: List<JsonElement>?): List<TasteTag> =
        items.orEmpty().mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("tag") ?: obj.str("name") ?: return@mapNotNull null
            val count = obj["count"]?.jsonPrimitive?.intOrNull ?: 1
            TasteTag(name = name, count = (count * 25).coerceAtMost(100))
        }

    private fun extractTagsFromMetadata(tagObj: JsonObject?): List<TasteTag> {
        if (tagObj == null) return emptyList()
        val all = (tagObj["recording"]?.asList().orEmpty() +
            tagObj["artist"]?.asList().orEmpty() +
            tagObj["release_group"]?.asList().orEmpty())
        return parseInlineTags(all)
    }

    private suspend fun resolveMbids(artist: String, track: String): Pair<String?, String?> {
        val key = "${artist.trim().lowercase()}|${track.trim().lowercase()}"
        mbidLookupCache[key]?.let { return it }

        if (userToken.isNotEmpty()) {
            val lbLookup = getJson(
                "$apiBaseUrl/1/metadata/lookup/?recording_name=${encode(track)}&artist_name=${encode(artist)}",
                useAuth = true,
            )
            val recMbid = lbLookup?.str("recording_mbid")
            val artMbid = lbLookup?.get("artist_mbids")?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
            if (recMbid != null || artMbid != null) {
                val result = recMbid to artMbid
                if (mbidLookupCache.size >= MAX_TAG_CACHE) mbidLookupCache.clear()
                mbidLookupCache[key] = result
                return result
            }
        }

        val root = getJson("$mbBaseUrl/recording/?query=${encode("recording:\"$track\" AND artist:\"$artist\"")}&fmt=json&limit=1")
            ?: return null to null
        val rec = root["recordings"]?.asList()?.firstOrNull()?.asObj()
        val recMbid = rec?.str("id")
        val artMbid = rec?.get("artist-credit")?.asList()?.firstOrNull()?.asObj()?.get("artist")?.asObj()?.str("id")
        val result = recMbid to artMbid
        if (mbidLookupCache.size >= MAX_TAG_CACHE) mbidLookupCache.clear()
        mbidLookupCache[key] = result
        return result
    }

    private suspend fun resolveArtistMbid(artist: String): String? {
        val root = getJson("$mbBaseUrl/artist/?query=${encode("artist:\"$artist\"")}&fmt=json&limit=1") ?: return null
        return root["artists"]?.asList()?.firstOrNull()?.asObj()?.str("id")
    }

    private suspend fun getJson(url: String, useAuth: Boolean = false): JsonObject? =
        fetchJsonElement(url, useAuth) as? JsonObject

    private suspend fun getJsonArray(url: String, useAuth: Boolean = false): JsonArray? =
        fetchJsonElement(url, useAuth) as? JsonArray

    private suspend fun fetchJsonElement(url: String, useAuth: Boolean): JsonElement? {
        val host = hostProvider() ?: return null
        val now = System.currentTimeMillis()
        responseCache[url]?.let { (ts, cached) ->
            if (now - ts < RESPONSE_CACHE_TTL_MS) return cached
        }
        val headers = buildMap {
            put("User-Agent", USER_AGENT)
            if (useAuth && userToken.isNotEmpty()) {
                put("Authorization", "Token $userToken")
            }
        }
        val response = requestGate.withPermit {
            runCatching {
                host.http(HttpRequest(url = url, method = "GET", headers = headers))
            }.getOrElse { err ->
                host.log("ListenBrainz HTTP error: ${err.message}")
                return null
            }
        }
        if (response.code == 204 || !response.ok) return null
        val parsed = runCatching { json.parseToJsonElement(response.text) }.getOrNull() ?: return null
        if (responseCache.size >= MAX_RESPONSE_CACHE) responseCache.clear()
        responseCache[url] = now to parsed
        return parsed
    }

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
        const val DEFAULT_LB_API_BASE = "https://api.listenbrainz.org"
        const val DEFAULT_LB_LABS_BASE = "https://labs.api.listenbrainz.org"
        const val DEFAULT_MB_API_BASE = "https://musicbrainz.org/ws/2"
        private const val USER_AGENT = "TasteFM/1.1.3 (https://github.com/Darsh-A/TasteFM-Mochy)"
        private const val SIMILAR_RECORDINGS_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_15_limit_50_skip_30_top_n_listeners_1000"
        private const val SIMILAR_ARTISTS_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
        private const val MAX_TAG_CACHE = 512
        private const val MAX_RESPONSE_CACHE = 128
        private const val RESPONSE_CACHE_TTL_MS = 120_000L
    }
}
