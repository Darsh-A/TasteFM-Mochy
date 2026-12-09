package com.tastefm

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

/**
 * ListenBrainz + MusicBrainz taste backend.
 * Works completely free without any API key or Pro subscription — only a ListenBrainz username is needed.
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

    override fun configure(username: String, apiKey: String) {
        // ListenBrainz public endpoints require no API key
    }

    override fun clearCaches() {
        trackTagCache.clear()
        artistTagCache.clear()
        mbidLookupCache.clear()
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
            ?: return emptyList()
        val recordings = root["payload"]?.asObj()?.get("recordings")?.asList() ?: return emptyList()
        return recordings.mapNotNull { el ->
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
    }

    override suspend fun getTopArtists(username: String, timeRange: String, limit: Int): List<TasteArtist> {
        val range = when (timeRange) {
            "short_term" -> "month"
            "medium_term" -> "half_yearly"
            "long_term" -> "all_time"
            else -> "month"
        }
        val root = getJson("$apiBaseUrl/1/stats/user/${encode(username)}/artists?range=$range&count=$limit")
            ?: return emptyList()
        val artists = root["payload"]?.asObj()?.get("artists")?.asList() ?: return emptyList()
        return artists.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("artist_name") ?: return@mapNotNull null
            val mbid = obj.str("artist_mbid")
            TasteArtist(
                name = name,
                mbid = mbid,
                url = mbid?.let { "https://listenbrainz.org/artist/$it" },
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
        return resolveRecordingsByMbid(mbids.take(25))
    }

    override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int): List<TasteTrack> {
        val resolvedRecMbid = mbid ?: resolveMbids(artist, track).first
        if (resolvedRecMbid != null) {
            val simArray = getJsonArray(
                "$labsBaseUrl/similar-recordings/json?recording_mbids=${encode(resolvedRecMbid)}&algorithm=$SIMILAR_ALGORITHM",
            )
            val simMbids = simArray.orEmpty()
                .mapNotNull { it.asObj()?.str("recording_mbid") }
                .filter { it != resolvedRecMbid }
                .take(limit.coerceAtMost(25))
            if (simMbids.isNotEmpty()) {
                val resolved = resolveRecordingsByMbid(simMbids)
                if (resolved.isNotEmpty()) return resolved
            }
        }
        // Fallback: artist's other top recordings from MusicBrainz/ListenBrainz
        return getArtistTopTracks(artist, mbid = resolveMbids(artist, track).second, limit = limit)
    }

    override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int): List<TasteArtist> {
        val artistMbid = mbid ?: resolveArtistMbid(artist) ?: return emptyList()
        val root = getJson("$apiBaseUrl/1/artist/${encode(artistMbid)}") ?: return emptyList()
        val simArray = root["similar_artists"]?.asObj()?.get("artists")?.asList()
            ?: root["similarArtists"]?.asList()
            ?: return emptyList()
        return simArray.take(limit).mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("name") ?: obj.str("artist_name") ?: return@mapNotNull null
            val simMbid = obj.str("artist_mbid") ?: obj.str("mbid")
            TasteArtist(name = name, mbid = simMbid, url = simMbid?.let { "https://listenbrainz.org/artist/$it" })
        }
    }

    override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int): List<TasteTrack> {
        val artistMbid = mbid ?: resolveArtistMbid(artist)
        if (artistMbid != null) {
            val root = getJson("$apiBaseUrl/1/artist/${encode(artistMbid)}")
            val popular = root?.get("popular_recordings")?.asList().orEmpty()
            val parsed = popular.take(limit).mapNotNull { el ->
                val obj = el.asObj() ?: return@mapNotNull null
                val title = obj.str("recording_name") ?: obj.str("name") ?: return@mapNotNull null
                val recMbid = obj.str("recording_mbid")
                val caaRelease = obj.str("caa_release_mbid")
                TasteTrack(
                    title = title,
                    artist = obj.str("artist_name") ?: artist,
                    album = obj.str("release_name"),
                    durationMs = obj["length"]?.jsonPrimitive?.longOrNull,
                    artworkUrl = caaRelease?.let { "https://coverartarchive.org/release/$it/front-500" },
                    recordingMbid = recMbid,
                    artistMbid = artistMbid,
                    url = recMbid?.let { "https://listenbrainz.org/recording/$it" },
                )
            }
            if (parsed.isNotEmpty()) return parsed
        }

        // MusicBrainz fallback search by artist
        val mbRoot = getJson("$mbBaseUrl/recording/?query=artist:${encode("\"$artist\"")}&fmt=json&limit=$limit")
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
            TasteTag(name = name, count = count * 20)
        }
        if (artistTagCache.size >= MAX_TAG_CACHE) artistTagCache.clear()
        artistTagCache[key] = tags
        return tags
    }

    private fun resolveRecordingsByMbid(mbids: List<String>): List<TasteTrack> {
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

    private fun extractTagsFromMetadata(tagObj: JsonObject?): List<TasteTag> {
        if (tagObj == null) return emptyList()
        val all = (tagObj["recording"]?.asList().orEmpty() +
            tagObj["artist"]?.asList().orEmpty() +
            tagObj["release_group"]?.asList().orEmpty())
        return all.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val name = obj.str("tag") ?: obj.str("name") ?: return@mapNotNull null
            val count = obj["count"]?.jsonPrimitive?.intOrNull ?: 1
            TasteTag(name = name, count = (count * 25).coerceAtMost(100))
        }
    }

    private fun resolveMbids(artist: String, track: String): Pair<String?, String?> {
        val key = "${artist.trim().lowercase()}|${track.trim().lowercase()}"
        mbidLookupCache[key]?.let { return it }
        val query = "recording:${encode("\"$track\"")} AND artist:${encode("\"$artist\"")}"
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

    private fun resolveArtistMbid(artist: String): String? {
        val root = getJson("$mbBaseUrl/artist/?query=${encode("artist:\"$artist\"")}&fmt=json&limit=1") ?: return null
        return root["artists"]?.asList()?.firstOrNull()?.asObj()?.str("id")
    }

    private fun getJson(url: String): JsonObject? {
        val host = hostProvider() ?: return null
        val response = runCatching {
            host.http(HttpRequest(url = url, method = "GET", headers = mapOf("User-Agent" to USER_AGENT)))
        }.getOrElse { err ->
            host.log("ListenBrainz HTTP error: ${err.message}")
            return null
        }
        if (!response.ok) return null
        return runCatching { json.parseToJsonElement(response.text).jsonObject }.getOrNull()
    }

    private fun getJsonArray(url: String): JsonArray? {
        val host = hostProvider() ?: return null
        val response = runCatching {
            host.http(HttpRequest(url = url, method = "GET", headers = mapOf("User-Agent" to USER_AGENT)))
        }.getOrElse { return null }
        if (!response.ok) return null
        return runCatching { json.parseToJsonElement(response.text) as? JsonArray }.getOrNull()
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
        private const val USER_AGENT = "TasteFM/1.1.0 (https://github.com/Darsh-A/TasteFM-Mochy)"
        private const val SIMILAR_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_15_limit_50_skip_30_top_n_listeners_1000"
        private const val MAX_TAG_CACHE = 512
    }
}
