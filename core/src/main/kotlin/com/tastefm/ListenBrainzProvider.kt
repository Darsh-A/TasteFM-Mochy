package com.tastefm

import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.ModuleHost
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * ListenBrainz + MusicBrainz taste backend.
 * Uses coalesced HTTP caching (including short-TTL negative caching for 204 stats),
 * ListenBrainz Tag Radio (/1/lb-radio/tags) for fast exploration & mood discovery,
 * batch recording metadata enrichment, and recent-listens fallback when batch stats are pending.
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
    private val artistMbidCache = ConcurrentHashMap<String, String>()
    private val httpCache = CoalescingHttpCache<JsonElement>(
        maxEntries = 192,
        positiveTtlMs = 180_000L,
        negativeTtlMs = 75_000L,
    )
    private val requestGate = Semaphore(4)
    private val mbGate = Semaphore(1)

    @Volatile
    private var userToken: String = ""

    override fun configure(username: String, apiKey: String) {
        this.userToken = apiKey.trim()
    }

    override fun clearCaches() {
        trackTagCache.clear()
        artistTagCache.clear()
        mbidLookupCache.clear()
        artistMbidCache.clear()
        httpCache.clear()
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
        val fetchCount = if (limit <= 16) 16 else limit
        val root = getJson("$apiBaseUrl/1/stats/user/${encode(username)}/recordings?range=$range&count=$fetchCount")
        val recordings = root?.get("payload")?.asObj()?.get("recordings")?.asList().orEmpty()
        val parsed = parseStatsRecordings(recordings)
        if (parsed.isNotEmpty()) return parsed.take(limit)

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
        val fetchCount = if (limit <= 16) 16 else limit
        val root = getJson("$apiBaseUrl/1/stats/user/${encode(username)}/artists?range=$range&count=$fetchCount")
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
        if (parsed.isNotEmpty()) return parsed.take(limit)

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
        val fetchCount = if (limit <= 100) 100 else limit
        val root = getJson("$apiBaseUrl/1/user/${encode(username)}/listens?count=$fetchCount")
            ?: return emptyList()
        val listens = root["payload"]?.asObj()?.get("listens")?.asList() ?: return emptyList()
        return listens.take(limit).mapNotNull { el ->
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
        return resolveRecordingsByMbid(mbids.take(25))
    }

    override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int): List<TasteTrack> {
        val (resolvedRecMbid, resolvedArtMbid) = if (mbid != null) (mbid to null) else resolveMbids(artist, track)
        if (resolvedRecMbid != null) {
            val simArray = getJsonArray(
                "$labsBaseUrl/similar-recordings/json?recording_mbids=${encode(resolvedRecMbid)}&algorithm=$SIMILAR_RECORDINGS_ALGORITHM",
                ttlMs = STATIC_CACHE_TTL_MS,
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
            ttlMs = STATIC_CACHE_TTL_MS,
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
                ttlMs = STATIC_CACHE_TTL_MS,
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
        val mbRoot = withTimeoutOrNull(MB_TIMEOUT_MS) {
            getJson("$mbBaseUrl/recording/?query=$query&fmt=json&limit=$limit", ttlMs = STATIC_CACHE_TTL_MS, isMusicBrainz = true)
        } ?: return emptyList()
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

    override suspend fun getTracksByTags(
        tags: List<String>,
        popBegin: Int,
        popEnd: Int,
        limit: Int,
    ): List<TasteTrack> {
        val cleaned = tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct().take(4)
        if (cleaned.isEmpty()) return emptyList()
        val params = cleaned.joinToString("&") { "tag=${encode(it)}" }
        val lo = popBegin.coerceIn(0, 95)
        val hi = popEnd.coerceIn(lo + 5, 100)
        val url = "$apiBaseUrl/1/lb-radio/tags?$params&operator=OR&pop_begin=$lo&pop_end=$hi&count=${limit.coerceIn(1, 30)}"
        val arr = getJsonArray(url, ttlMs = STATIC_CACHE_TTL_MS) ?: return emptyList()
        val percentByMbid = LinkedHashMap<String, Double>()
        for (el in arr) {
            val obj = el.asObj() ?: continue
            val mbid = obj.str("recording_mbid") ?: continue
            val pct = runCatching { obj["percent"]?.jsonPrimitive?.doubleOrNull }.getOrNull()
            if (mbid !in percentByMbid) {
                percentByMbid[mbid] = pct ?: 50.0
            }
        }
        if (percentByMbid.isEmpty()) return emptyList()
        return resolveRecordingsByMbid(percentByMbid.keys.take(25), percentByMbid)
    }

    override suspend fun batchEnrichTracks(tracks: List<TasteTrack>): List<TasteTrack> {
        if (tracks.isEmpty()) return tracks
        val missingMbids = tracks
            .asSequence()
            .filter { it.tags.isEmpty() && !it.recordingMbid.isNullOrBlank() }
            .mapNotNull { t ->
                val key = "${t.artist.trim().lowercase()}|${t.title.trim().lowercase()}"
                if (trackTagCache.containsKey(key)) null else t.recordingMbid
            }
            .distinct()
            .take(50)
            .toList()

        val resolvedByMbid = if (missingMbids.isNotEmpty()) {
            coroutineScope {
                missingMbids.chunked(25).map { chunk ->
                    async { resolveRecordingsByMbid(chunk) }
                }.awaitAll().flatten().associateBy { it.recordingMbid }
            }
        } else {
            emptyMap()
        }

        return tracks.map { t ->
            if (t.tags.isNotEmpty()) return@map t
            val key = "${t.artist.trim().lowercase()}|${t.title.trim().lowercase()}"
            val cachedTags = trackTagCache[key]
            val enriched = t.recordingMbid?.let { resolvedByMbid[it] }
            when {
                enriched != null -> t.copy(
                    tags = enriched.tags.ifEmpty { cachedTags.orEmpty() },
                    artworkUrl = t.artworkUrl ?: enriched.artworkUrl,
                    album = t.album ?: enriched.album,
                    artistMbid = t.artistMbid ?: enriched.artistMbid,
                    releaseYear = t.releaseYear ?: enriched.releaseYear,
                )
                !cachedTags.isNullOrEmpty() -> t.copy(tags = cachedTags)
                else -> t
            }
        }
    }

    override suspend fun getLovedTracks(username: String, limit: Int): List<TasteTrack> =
        fetchFeedbackTracks(username, score = 1, limit = limit)

    override suspend fun getDislikedTracks(username: String, limit: Int): List<TasteTrack> =
        fetchFeedbackTracks(username, score = -1, limit = limit)

    private suspend fun fetchFeedbackTracks(username: String, score: Int, limit: Int): List<TasteTrack> {
        val root = getJson(
            "$apiBaseUrl/1/feedback/user/${encode(username)}/get-feedback?score=$score&count=${limit.coerceIn(1, 50)}&metadata=true",
        ) ?: return emptyList()
        val items = root["feedback"]?.asList().orEmpty()
        return items.mapNotNull { el ->
            val obj = el.asObj() ?: return@mapNotNull null
            val meta = obj["track_metadata"]?.asObj()
            val title = meta?.str("track_name") ?: return@mapNotNull null
            val artist = meta.str("artist_name") ?: return@mapNotNull null
            val mbidMap = meta["mbid_mapping"]?.asObj()
            val recMbid = obj.str("recording_mbid") ?: mbidMap?.str("recording_mbid")
            val artMbid = mbidMap?.get("artist_mbids")?.asList()?.firstOrNull()?.jsonPrimitive?.contentOrNull
            val caaRelease = mbidMap?.str("caa_release_mbid")
            TasteTrack(
                title = title,
                artist = artist,
                album = meta.str("release_name"),
                artworkUrl = caaRelease?.let { "https://coverartarchive.org/release/$it/front-500" },
                recordingMbid = recMbid,
                artistMbid = artMbid,
                url = recMbid?.let { "https://listenbrainz.org/recording/$it" },
            )
        }
    }

    override suspend fun getChartTopTracks(limit: Int): List<TasteTrack> {
        val root = getJson("$apiBaseUrl/1/stats/sitewide/recordings?range=week&count=${limit.coerceIn(1, 50)}", ttlMs = STATIC_CACHE_TTL_MS)
            ?: return emptyList()
        val recordings = root["payload"]?.asObj()?.get("recordings")?.asList().orEmpty()
        return parseStatsRecordings(recordings)
    }

    override suspend fun getTrackTags(artist: String, track: String, mbid: String?): List<TasteTag> {
        val key = "${artist.trim().lowercase()}|${track.trim().lowercase()}"
        trackTagCache[key]?.let { return it }
        val recMbid = mbid ?: return emptyList()
        val resolved = resolveRecordingsByMbid(listOf(recMbid))
        val tags = resolved.firstOrNull()?.tags.orEmpty()
        if (tags.isNotEmpty()) {
            if (trackTagCache.size >= MAX_TAG_CACHE) trackTagCache.clear()
            trackTagCache[key] = tags
        }
        return tags
    }

    override suspend fun getArtistTagsBatch(artists: List<TasteArtist>): Map<String, List<TasteTag>> {
        if (artists.isEmpty()) return emptyMap()
        val result = HashMap<String, List<TasteTag>>()
        val missingMbids = LinkedHashMap<String, String>()
        for (artist in artists) {
            val key = artist.name.trim().lowercase()
            val cached = artistTagCache[key]
            if (cached != null) {
                result[key] = cached
            } else {
                val mbid = artist.mbid?.trim()?.takeIf { it.isNotEmpty() }
                if (mbid != null) missingMbids.putIfAbsent(mbid, key)
            }
        }
        if (missingMbids.isEmpty()) return result

        coroutineScope {
            missingMbids.keys.chunked(20).map { chunk ->
                async {
                    val joined = chunk.joinToString(",")
                    val arr = getJsonArray("$apiBaseUrl/1/metadata/artist/?artist_mbids=$joined&inc=tag", ttlMs = STATIC_CACHE_TTL_MS)
                    arr.orEmpty().forEach { el ->
                        val obj = el.asObj() ?: return@forEach
                        val mbid = obj.str("artist_mbid") ?: obj.str("mbid")
                        val name = obj.str("name")?.trim()?.lowercase()
                        val tags = parseInlineTags(obj["tag"]?.asObj()?.get("artist")?.asList())
                        val key = name ?: mbid?.let { missingMbids[it] } ?: return@forEach
                        if (artistTagCache.size >= MAX_TAG_CACHE) artistTagCache.clear()
                        artistTagCache[key] = tags
                        missingMbids[mbid]?.let { requestedKey ->
                            artistTagCache[requestedKey] = tags
                            result[requestedKey] = tags
                        }
                        result[key] = tags
                    }
                }
            }.awaitAll()
        }
        return result
    }

    override suspend fun getArtistTags(artist: String, mbid: String?): List<TasteTag> {
        val key = artist.trim().lowercase()
        artistTagCache[key]?.let { return it }
        if (!mbid.isNullOrBlank()) {
            val batched = getArtistTagsBatch(listOf(TasteArtist(artist, mbid = mbid)))
            batched[key]?.let { return it }
        }
        val resolvedMbid = mbid ?: resolveArtistMbid(artist) ?: return emptyList()
        if (mbid.isNullOrBlank()) {
            val batched = getArtistTagsBatch(listOf(TasteArtist(artist, mbid = resolvedMbid)))
            batched[key]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val root = withTimeoutOrNull(MB_TIMEOUT_MS) {
            getJson("$mbBaseUrl/artist/$resolvedMbid?inc=tags&fmt=json", ttlMs = STATIC_CACHE_TTL_MS, isMusicBrainz = true)
        } ?: return emptyList()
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

    private fun parseStatsRecordings(recordings: List<JsonElement>): List<TasteTrack> =
        recordings.mapNotNull { el ->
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

    private suspend fun resolveRecordingsByMbid(
        mbids: List<String>,
        percentByMbid: Map<String, Double> = emptyMap(),
    ): List<TasteTrack> {
        if (mbids.isEmpty()) return emptyList()
        val joined = mbids.joinToString(",")
        val root = getJson(
            "$apiBaseUrl/1/metadata/recording/?recording_mbids=$joined&inc=artist+tag+release",
            ttlMs = STATIC_CACHE_TTL_MS,
        ) ?: return emptyList()

        return mbids.mapNotNull { id ->
            val entry = root[id]?.asObj() ?: return@mapNotNull null
            val rec = entry["recording"]?.asObj() ?: return@mapNotNull null
            val artistObj = entry["artist"]?.asObj()
            val releaseObj = entry["release"]?.asObj()
            val title = rec.str("name") ?: return@mapNotNull null
            val artistName = artistObj?.str("name") ?: return@mapNotNull null
            val artistMbid = artistObj["artists"]?.asList()?.firstOrNull()?.asObj()?.str("artist_mbid")
            val caaRelease = releaseObj?.str("caa_release_mbid")
            val tagObj = entry["tag"]?.asObj()
            val tags = extractTagsFromMetadata(tagObj)
            val artistOnlyTags = parseInlineTags(tagObj?.get("artist")?.asList())

            // Warm both tag caches from this single batch response
            val trackKey = "${artistName.trim().lowercase()}|${title.trim().lowercase()}"
            if (tags.isNotEmpty()) {
                if (trackTagCache.size >= MAX_TAG_CACHE) trackTagCache.clear()
                trackTagCache.putIfAbsent(trackKey, tags)
            }
            if (artistOnlyTags.isNotEmpty()) {
                val artKey = artistName.trim().lowercase()
                if (artistTagCache.size >= MAX_TAG_CACHE) artistTagCache.clear()
                artistTagCache.putIfAbsent(artKey, artistOnlyTags)
            }

            val year = runCatching { releaseObj?.get("year")?.jsonPrimitive?.intOrNull }.getOrNull()
                ?: extractYear(rec.str("first_release_date"))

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
                popularityPercent = percentByMbid[id],
                releaseYear = year,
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
                ttlMs = STATIC_CACHE_TTL_MS,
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

        val root = withTimeoutOrNull(MB_TIMEOUT_MS) {
            getJson(
                "$mbBaseUrl/recording/?query=${encode("recording:\"$track\" AND artist:\"$artist\"")}&fmt=json&limit=1",
                ttlMs = STATIC_CACHE_TTL_MS,
                isMusicBrainz = true,
            )
        } ?: return null to null
        val rec = root["recordings"]?.asList()?.firstOrNull()?.asObj()
        val recMbid = rec?.str("id")
        val artMbid = rec?.get("artist-credit")?.asList()?.firstOrNull()?.asObj()?.get("artist")?.asObj()?.str("id")
        val result = recMbid to artMbid
        if (mbidLookupCache.size >= MAX_TAG_CACHE) mbidLookupCache.clear()
        mbidLookupCache[key] = result
        return result
    }

    private suspend fun resolveArtistMbid(artist: String): String? {
        val key = artist.trim().lowercase()
        artistMbidCache[key]?.let { return it }
        val root = withTimeoutOrNull(MB_TIMEOUT_MS) {
            getJson("$mbBaseUrl/artist/?query=${encode("artist:\"$artist\"")}&fmt=json&limit=1", ttlMs = STATIC_CACHE_TTL_MS, isMusicBrainz = true)
        } ?: return null
        val mbid = root["artists"]?.asList()?.firstOrNull()?.asObj()?.str("id") ?: return null
        if (artistMbidCache.size >= MAX_TAG_CACHE) artistMbidCache.clear()
        artistMbidCache[key] = mbid
        return mbid
    }

    private suspend fun getJson(
        url: String,
        useAuth: Boolean = false,
        ttlMs: Long = 180_000L,
        isMusicBrainz: Boolean = false,
    ): JsonObject? = fetchJsonElement(url, useAuth, ttlMs, isMusicBrainz) as? JsonObject

    private suspend fun getJsonArray(
        url: String,
        useAuth: Boolean = false,
        ttlMs: Long = 180_000L,
        isMusicBrainz: Boolean = false,
    ): JsonArray? = fetchJsonElement(url, useAuth, ttlMs, isMusicBrainz) as? JsonArray

    private suspend fun fetchJsonElement(
        url: String,
        useAuth: Boolean,
        ttlMs: Long,
        isMusicBrainz: Boolean,
    ): JsonElement? {
        val host = hostProvider() ?: return null
        return httpCache.getOrFetch(url, ttlMs = ttlMs) {
            val headers = buildMap {
                put("User-Agent", USER_AGENT)
                if (useAuth && userToken.isNotEmpty()) {
                    put("Authorization", "Token $userToken")
                }
            }
            val gate = if (isMusicBrainz) mbGate else requestGate
            val response = gate.withPermit {
                runCatching {
                    host.http(HttpRequest(url = url, method = "GET", headers = headers))
                }.getOrElse { err ->
                    host.log("ListenBrainz HTTP error: ${err.message}")
                    return@getOrFetch null
                }
            }
            if (response.code == 204 || !response.ok) return@getOrFetch null
            runCatching { json.parseToJsonElement(response.text) }.getOrNull()
        }
    }

    private fun extractYear(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return Regex("\\b(19\\d{2}|20\\d{2})\\b").find(raw)?.value?.toIntOrNull()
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
        private const val USER_AGENT = "TasteFM/2.0.1 (https://github.com/Darsh-A/TasteFM-Mochy)"
        private const val SIMILAR_RECORDINGS_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_15_limit_50_skip_30_top_n_listeners_1000"
        private const val SIMILAR_ARTISTS_ALGORITHM =
            "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
        private const val MAX_TAG_CACHE = 512
        private const val STATIC_CACHE_TTL_MS = 1_800_000L
        private const val MB_TIMEOUT_MS = 3_000L
    }
}
