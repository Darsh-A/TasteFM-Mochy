package com.mochyy.mochyfm

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.IntegrationArtist
import com.mochyy.mochymusic.module.IntegrationCapability
import com.mochyy.mochymusic.module.IntegrationHistoryEntry
import com.mochyy.mochymusic.module.IntegrationProfile
import com.mochyy.mochymusic.module.IntegrationShelf
import com.mochyy.mochymusic.module.IntegrationTopStats
import com.mochyy.mochymusic.module.IntegrationTrack
import com.mochyy.mochymusic.module.MODULE_API_VERSION
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleIdentity
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ServiceIntegrationModule
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Mochy Home & Algorithm module powered by Last.fm.
 *
 * Attaches to Mochy's Home (`MadeForYou`, `TopStats`, `History`) and Queue (`Recommendations`, `Radio`)
 * slots in the App Modules graph, replacing Home suggestions and Up Next / Queue plays with
 * Last.fm similarity & listening-history recommendations, while gating out lo-fi, sleep, and
 * user-specified tags by default.
 */
class LastFmModule @JvmOverloads constructor(
    apiBaseUrl: String = LastFmClient.DEFAULT_API_BASE,
) : ServiceIntegrationModule, ModuleFields, ModuleIdentity {

    override val info = ModuleInfo(
        id = MODULE_ID,
        name = "Last.fm",
        version = "1.0.0",
        description = "Home suggestions, Next Plays, and Queue recommendations powered by Last.fm, with built-in Lo-fi & Sleep music gating.",
        apiVersion = MODULE_API_VERSION,
        sourceUrl = "https://github.com/realidkroo/Mochy-Music",
        author = "MochyFM",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Integration)

    override val category: String = "integrations"
    override val subcategory: String = "home_and_algorithm"
    override val flairs: List<String> = listOf("Home & Algo", "Queue", "Lo-fi/Sleep Gate")

    override val integrationCapabilities: Set<IntegrationCapability> = setOf(
        IntegrationCapability.MadeForYou,
        IntegrationCapability.Recommendations,
        IntegrationCapability.Radio,
        IntegrationCapability.TopStats,
        IntegrationCapability.History,
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = FIELD_USERNAME,
            label = "Last.fm Username",
            kind = FieldKind.Text,
            default = "",
            hint = "your_lastfm_username",
            description = "Public Last.fm username used for Home shelves, Top Stats, and personalized queue seeds.",
        ),
        ModuleField(
            id = FIELD_API_KEY,
            label = "Last.fm API Key",
            kind = FieldKind.Text,
            default = "",
            hint = "32-character API key",
            description = "Free read-only API key from last.fm/api/account/create.",
        ),
        ModuleField(
            id = FIELD_GATE_LOFI_SLEEP,
            label = "Gate Lo-fi & Sleep Music",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Exclude lo-fi, chillhop, sleep, ambient noise, and meditation tracks from Home suggestions and Queue / Next Plays.",
        ),
        ModuleField(
            id = FIELD_GATE_TOP_STATS,
            label = "Gate Top Stats & Shelves",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Also apply the Lo-fi & Sleep gate to your Last.fm Rotation, Favorites, and Home shelves.",
        ),
        ModuleField(
            id = FIELD_CUSTOM_GATED_TAGS,
            label = "Additional Gated Tags",
            kind = FieldKind.Text,
            default = "",
            hint = "e.g. asmr, rain, white noise",
            description = "Comma-separated extra Last.fm tags or keywords to exclude when the gate is enabled.",
        ),
    )

    private var host: ModuleHost? = null
    private val client = LastFmClient(hostProvider = { host }, apiBaseUrl = apiBaseUrl)

    @Volatile
    private var username: String = ""

    @Volatile
    private var apiKey: String = ""

    @Volatile
    internal var gateFilter: MusicGateFilter = MusicGateFilter(
        enabled = true,
        gateTopStatsAndShelves = true,
        customTagsRaw = "",
    )
        private set

    override fun attach(host: ModuleHost) {
        this.host = host
        val stored = buildMap {
            fields.forEach { field ->
                val value = host.storage.get(storageKey(field.id))
                if (value != null) put(field.id, value)
            }
        }
        applyFieldValues(stored)
    }

    override fun onFields(values: Map<String, String>) {
        val currentHost = host
        if (currentHost != null) {
            values.forEach { (k, v) ->
                currentHost.storage.set(storageKey(k), v)
            }
        }
        applyFieldValues(values)
    }

    override fun accountState(): AccountState {
        val user = username.trim()
        val key = apiKey.trim()
        return if (user.isNotEmpty() && key.isNotEmpty()) {
            AccountState.SignedIn("Last.fm: $user")
        } else {
            AccountState.SignedOut
        }
    }

    override suspend fun verifyAccount(): AccountState {
        val user = username.trim()
        val key = apiKey.trim()
        if (user.isEmpty() || key.isEmpty()) return AccountState.SignedOut
        val info = client.getUserInfo(user)
            ?: return AccountState.Expired("Could not reach Last.fm or invalid username/API key")
        return AccountState.SignedIn("Last.fm: ${info.name}")
    }

    override fun signOut() {
        username = ""
        apiKey = ""
        client.apiKey = ""
        client.clearCaches()
        host?.storage?.set(storageKey(FIELD_USERNAME), "")
        host?.storage?.set(storageKey(FIELD_API_KEY), "")
    }

    override fun profile(): IntegrationProfile? {
        val user = username.trim()
        if (user.isEmpty() || apiKey.isEmpty()) return null
        val info = client.getUserInfo(user) ?: return IntegrationProfile(
            displayName = user,
            handle = user,
            profileUrl = "https://www.last.fm/user/$user",
        )
        return IntegrationProfile(
            displayName = info.realName ?: info.name,
            handle = info.name,
            avatarUrl = info.avatarUrl,
            region = info.country,
            planLabel = info.playcount?.let { "$it scrobbles" },
            profileUrl = info.url ?: "https://www.last.fm/user/${info.name}",
        )
    }

    override suspend fun topStats(timeRange: String, limit: Int): IntegrationTopStats {
        val user = username.trim()
        if (user.isEmpty() || apiKey.isEmpty()) return IntegrationTopStats(timeRange)
        val period = when (timeRange) {
            "short_term" -> "1month"
            "medium_term" -> "6month"
            "long_term" -> "overall"
            else -> "1month"
        }
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) (limit * 2).coerceAtMost(50) else limit

        val (rawTracks, rawArtists) = coroutineScope {
            val tDef = async { client.getUserTopTracks(user, period = period, limit = fetchLimit) }
            val aDef = async { client.getUserTopArtists(user, period = period, limit = fetchLimit) }
            tDef.await() to aDef.await()
        }

        val tracks = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(rawTracks, client, maxResults = limit)
        } else {
            rawTracks.take(limit)
        }

        val artists = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterArtists(rawArtists, client, maxResults = limit)
        } else {
            rawArtists.take(limit)
        }

        return IntegrationTopStats(
            timeRange = timeRange,
            topTracks = tracks.map { it.toIntegrationTrack() },
            topArtists = artists.map { it.toIntegrationArtist() },
        )
    }

    override suspend fun listeningHistory(limit: Int): List<IntegrationHistoryEntry> {
        val user = username.trim()
        if (user.isEmpty() || apiKey.isEmpty()) return emptyList()
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) (limit * 2).coerceAtMost(60) else limit
        val raw = client.getUserRecentTracks(user, limit = fetchLimit)
        val filtered = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(raw, client, maxResults = limit)
        } else {
            raw.take(limit)
        }
        return filtered.map { track ->
            IntegrationHistoryEntry(
                track = track.toIntegrationTrack(),
                playedAtMs = track.playedAtMs,
                contextName = "Last.fm Scrobble",
            )
        }
    }

    override suspend fun personalizedShelves(): List<IntegrationShelf> {
        val user = username.trim()
        if (user.isEmpty() || apiKey.isEmpty()) return emptyList()

        val (recentRaw, topArtistsRaw) = coroutineScope {
            val recentDef = async { client.getUserRecentTracks(user, limit = 16) }
            val artistsDef = async { client.getUserTopArtists(user, period = "1month", limit = 10) }
            recentDef.await() to artistsDef.await()
        }

        // Always gate seeds so lo-fi/sleep scrobbles don't drive Home shelves when the gate is on
        val cleanRecentSeeds = gateFilter.filterTracks(recentRaw, client, maxResults = 3)
        val cleanArtistSeeds = gateFilter.filterArtists(topArtistsRaw, client, maxResults = 3)

        val shelves = mutableListOf<IntegrationShelf>()

        // Shelf 1: Based on recent scrobbles
        if (cleanRecentSeeds.isNotEmpty()) {
            val seed = cleanRecentSeeds.first()
            val similarRaw = client.getSimilarTracks(seed.artist, seed.title, limit = 24)
            val similarClean = gateFilter.filterTracks(similarRaw, client, maxResults = 12)
            if (similarClean.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "lfm_recent_mix",
                    title = "Inspired by ${seed.title}",
                    subtitle = "Last.fm similar tracks",
                    kind = "tracks",
                    tracks = similarClean.map { it.toIntegrationTrack() },
                )
            }
        }

        // Shelf 2: Discover from similar artists to user's top artists
        if (cleanArtistSeeds.isNotEmpty()) {
            val artistCandidates = coroutineScope {
                cleanArtistSeeds.take(2).map { artist ->
                    async { client.getSimilarArtists(artist.name, limit = 4) }
                }.awaitAll().flatten()
            }.distinctBy { it.name.trim().lowercase() }

            val cleanSimilarArtists = gateFilter.filterArtists(artistCandidates, client, maxResults = 4)
            val discoveredRaw = coroutineScope {
                cleanSimilarArtists.map { simArtist ->
                    async { client.getArtistTopTracks(simArtist.name, limit = 4) }
                }.awaitAll().flatten()
            }
            val discoveredClean = gateFilter.filterTracks(discoveredRaw, client, maxResults = 12)
            if (discoveredClean.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "lfm_discover_artists",
                    title = "Artists You Might Like",
                    subtitle = "Based on your Last.fm taste",
                    kind = "tracks",
                    tracks = discoveredClean.map { it.toIntegrationTrack() },
                )
            }
        }

        return shelves
    }

    override suspend fun matchTrackLink(
        title: String,
        artists: List<String>,
        album: String?,
        durationMs: Long?,
        isrc: String?,
    ): String? {
        val primaryArtist = artists.firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        return TrackIdCodec.buildTrackShareUrl(primaryArtist, cleanTitle)
    }

    override suspend fun recommendations(
        seedTracks: List<String>,
        seedArtists: List<String>,
        limit: Int,
    ): List<IntegrationTrack> {
        if (apiKey.trim().isEmpty()) return emptyList()

        val decodedTracks = seedTracks.mapNotNull { TrackIdCodec.decodeTrackId(it) }.toMutableList()
        val decodedArtists = seedArtists.mapNotNull { TrackIdCodec.decodeArtistId(it) }.toMutableList()

        // Fallback to user's gated recent/top tracks if no explicit seeds were provided
        if (decodedTracks.isEmpty() && decodedArtists.isEmpty()) {
            val user = username.trim()
            if (user.isNotEmpty()) {
                val recent = gateFilter.filterTracks(
                    client.getUserRecentTracks(user, limit = 10),
                    client,
                    maxResults = 3,
                )
                recent.forEach { decodedTracks += (it.artist to it.title) }
            }
        }

        val seedKeys = decodedTracks.map { (a, t) -> "${a.trim().lowercase()}|${t.trim().lowercase()}" }.toSet()
        val candidates = mutableListOf<LastFmTrack>()

        // 1. Track-seeded similarity
        if (decodedTracks.isNotEmpty()) {
            val perSeedLimit = ((limit * 2) / decodedTracks.size).coerceIn(12, 35)
            val fromTracks = coroutineScope {
                decodedTracks.take(4).map { (artist, title) ->
                    async {
                        val similar = client.getSimilarTracks(artist, title, limit = perSeedLimit)
                        if (similar.size >= 4) {
                            similar
                        } else {
                            // Supplement sparse track.getSimilar with similar artists' top tracks
                            val simArtists = client.getSimilarArtists(artist, limit = 3)
                            val artistTracks = simArtists.flatMap { client.getArtistTopTracks(it.name, limit = 4) }
                            similar + artistTracks
                        }
                    }
                }.awaitAll().flatten()
            }
            candidates += fromTracks
        }

        // 2. Artist-seeded similarity
        if (decodedArtists.isNotEmpty()) {
            val fromArtists = coroutineScope {
                decodedArtists.take(4).map { artistName ->
                    async {
                        val simArtists = client.getSimilarArtists(artistName, limit = 5)
                        val simTracks = simArtists.flatMap { client.getArtistTopTracks(it.name, limit = 4) }
                        if (simTracks.isNotEmpty()) simTracks else client.getArtistTopTracks(artistName, limit = 8)
                    }
                }.awaitAll().flatten()
            }
            candidates += fromArtists
        }

        // 3. Last-resort global chart fallback if seeds yielded nothing
        if (candidates.isEmpty()) {
            candidates += client.getChartTopTracks(limit = (limit * 2).coerceAtMost(50))
        }

        val deduplicated = candidates
            .distinctBy { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }
            .filterNot { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" in seedKeys }

        val gated = gateFilter.filterTracks(deduplicated, client, maxResults = limit)
        return gated.map { it.toIntegrationTrack() }
    }

    override fun trimMemory() {
        client.clearCaches()
    }

    private fun applyFieldValues(values: Map<String, String>) {
        values[FIELD_USERNAME]?.let { username = it.trim() }
        values[FIELD_API_KEY]?.let {
            apiKey = it.trim()
            client.apiKey = apiKey
        }
        val gateEnabled = values[FIELD_GATE_LOFI_SLEEP]?.toBooleanStrictOrNull() ?: gateFilter.enabled
        val gateStats = values[FIELD_GATE_TOP_STATS]?.toBooleanStrictOrNull() ?: gateFilter.gateTopStatsAndShelves
        val customRaw = values[FIELD_CUSTOM_GATED_TAGS] ?: gateFilter.customTags.joinToString(",")
        gateFilter = MusicGateFilter(
            enabled = gateEnabled,
            gateTopStatsAndShelves = gateStats,
            customTagsRaw = customRaw,
        )
    }

    private fun LastFmTrack.toIntegrationTrack(): IntegrationTrack = IntegrationTrack(
        id = TrackIdCodec.encodeTrackId(artist, title),
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        artworkUrl = artworkUrl,
        shareUrl = url ?: TrackIdCodec.buildTrackShareUrl(artist, title),
        playedAtMs = playedAtMs,
        sourceId = MODULE_ID,
    )

    private fun LastFmArtist.toIntegrationArtist(): IntegrationArtist = IntegrationArtist(
        id = TrackIdCodec.encodeArtistId(name),
        name = name,
        artworkUrl = artworkUrl,
        shareUrl = url ?: TrackIdCodec.buildArtistShareUrl(name),
    )

    private fun storageKey(fieldId: String): String = "field_$fieldId"

    companion object {
        const val MODULE_ID = "lastfm"
        const val FIELD_USERNAME = "username"
        const val FIELD_API_KEY = "api_key"
        const val FIELD_GATE_LOFI_SLEEP = "gate_lofi_sleep"
        const val FIELD_GATE_TOP_STATS = "gate_top_stats"
        const val FIELD_CUSTOM_GATED_TAGS = "custom_gated_tags"
    }
}
