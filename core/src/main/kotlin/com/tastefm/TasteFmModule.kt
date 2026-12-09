package com.tastefm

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
import com.mochyy.mochymusic.module.StreamOption
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * TasteFM — Multi-service scrobble & taste integration (ListenBrainz, Last.fm, Libre.fm)
 * for personalized suggestions, rotation shelves, and Up Next radio, with built-in
 * Lo-fi & Sleep music gating.
 */
class TasteFmModule @JvmOverloads constructor(
    private val customProviders: Map<TasteService, TasteProvider>? = null,
) : ServiceIntegrationModule, ModuleFields, ModuleIdentity {

    override val info = ModuleInfo(
        id = MODULE_ID,
        name = "TasteFM",
        version = "1.1.3",
        description = "Personalized suggestions, rotation shelves, and Up Next radio powered by ListenBrainz, Last.fm, and Libre.fm — with built-in Lo-fi & Sleep gating.",
        apiVersion = MODULE_API_VERSION,
        sourceUrl = "https://github.com/Darsh-A/TasteFM-Mochy",
        author = "TasteFM",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Integration)

    override val category: String = "integrations"
    override val subcategory: String = "recommendations"
    override val flairs: List<String> = listOf("ListenBrainz", "Last.fm", "Lo-fi/Sleep Gate")

    override val integrationCapabilities: Set<IntegrationCapability> = setOf(
        IntegrationCapability.MadeForYou,
        IntegrationCapability.Recommendations,
        IntegrationCapability.Radio,
        IntegrationCapability.TopStats,
        IntegrationCapability.History,
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = FIELD_SERVICE,
            label = "Service",
            kind = FieldKind.Select,
            default = TasteService.LISTENBRAINZ.id,
            options = listOf(
                StreamOption(
                    TasteService.LISTENBRAINZ.id,
                    "ListenBrainz (No API Key)",
                    "Free & open-source — only your ListenBrainz username is needed",
                ),
                StreamOption(
                    TasteService.LASTFM.id,
                    "Last.fm (API Key Required)",
                    "Uses your Last.fm username and Last.fm API key",
                ),
                StreamOption(
                    TasteService.LIBREFM.id,
                    "Libre.fm",
                    "Free Audioscrobbler-compatible service — only your username is needed",
                ),
            ),
            description = "Choose which scrobble service powers your suggestions and Up Next radio.",
        ),
        ModuleField(
            id = FIELD_USERNAME,
            label = "Username",
            kind = FieldKind.Text,
            default = "",
            hint = "your_username",
            description = "Your public ListenBrainz, Last.fm, or Libre.fm username.",
        ),
        ModuleField(
            id = FIELD_API_KEY,
            label = "API Key / User Token",
            kind = FieldKind.Text,
            default = "",
            hint = "Optional for ListenBrainz, required for Last.fm",
            description = "Optional ListenBrainz user token (unlocks fast metadata & artist top tracks) or required Last.fm API key.",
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
            description = "Also apply the Lo-fi & Sleep gate to your Rotation, Favorites, and personalized shelves.",
        ),
        ModuleField(
            id = FIELD_CUSTOM_GATED_TAGS,
            label = "Additional Gated Tags",
            kind = FieldKind.Text,
            default = "",
            hint = "e.g. asmr, rain, white noise",
            description = "Comma-separated extra tags or keywords to exclude when the gate is enabled.",
        ),
    )

    private var host: ModuleHost? = null

    private val providers: Map<TasteService, TasteProvider> by lazy {
        customProviders ?: mapOf(
            TasteService.LISTENBRAINZ to ListenBrainzProvider(hostProvider = { host }),
            TasteService.LASTFM to AudioscrobblerProvider(TasteService.LASTFM, hostProvider = { host }),
            TasteService.LIBREFM to AudioscrobblerProvider(TasteService.LIBREFM, hostProvider = { host }),
        )
    }

    @Volatile
    private var activeService: TasteService = TasteService.LISTENBRAINZ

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

    private fun provider(): TasteProvider = providers.getValue(activeService)

    private fun isConfigured(): Boolean {
        val userOk = username.trim().isNotEmpty()
        val keyOk = !activeService.requiresApiKey || apiKey.trim().isNotEmpty()
        return userOk && keyOk
    }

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
        return if (isConfigured()) {
            AccountState.SignedIn("${activeService.label}: ${username.trim()}")
        } else {
            AccountState.SignedOut
        }
    }

    override suspend fun verifyAccount(): AccountState {
        if (!isConfigured()) return AccountState.SignedOut
        val user = username.trim()
        val p = provider()
        val profile = p.getUserProfile(user)
        if (profile == null) {
            val detail = (p as? AudioscrobblerProvider)?.lastError
                ?: "Could not verify ${activeService.label} user '$user'"
            return AccountState.Expired(detail)
        }
        val recentCount = p.getRecentTracks(user, 5).size
        val topCount = p.getTopTracks(user, "short_term", 5).size
        return AccountState.SignedIn("${activeService.label}: ${profile.username} ($topCount top, $recentCount recent)")
    }

    override fun signOut() {
        username = ""
        apiKey = ""
        providers.values.forEach { it.clearCaches() }
        host?.storage?.set(storageKey(FIELD_USERNAME), "")
        host?.storage?.set(storageKey(FIELD_API_KEY), "")
    }

    override fun profile(): IntegrationProfile? {
        if (!isConfigured()) return null
        val user = username.trim()
        return IntegrationProfile(
            displayName = user,
            handle = user,
            planLabel = activeService.label,
            profileUrl = when (activeService) {
                TasteService.LISTENBRAINZ -> "https://listenbrainz.org/user/$user"
                TasteService.LASTFM -> "https://www.last.fm/user/$user"
                TasteService.LIBREFM -> "https://libre.fm/user/$user"
            },
        )
    }

    override suspend fun topStats(timeRange: String, limit: Int): IntegrationTopStats {
        if (!isConfigured()) return IntegrationTopStats(timeRange)
        val user = username.trim()
        val p = provider()
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) (limit + 6).coerceAtMost(30) else limit

        val (rawTracks, rawArtists) = coroutineScope {
            val tDef = async { p.getTopTracks(user, timeRange, fetchLimit) }
            val aDef = async { p.getTopArtists(user, timeRange, fetchLimit) }
            tDef.await() to aDef.await()
        }

        val tracks = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(rawTracks, p, maxResults = limit)
        } else {
            rawTracks.take(limit)
        }

        val artists = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterArtists(rawArtists, p, maxResults = limit)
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
        if (!isConfigured()) return emptyList()
        val p = provider()
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) (limit * 2).coerceAtMost(60) else limit
        val raw = p.getRecentTracks(username.trim(), fetchLimit)
        val filtered = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(raw, p, maxResults = limit)
        } else {
            raw.take(limit)
        }
        return filtered.map { track ->
            IntegrationHistoryEntry(
                track = track.toIntegrationTrack(),
                playedAtMs = track.playedAtMs,
                contextName = "${activeService.label} Scrobble",
            )
        }
    }

    override suspend fun personalizedShelves(): List<IntegrationShelf> {
        if (!isConfigured()) return emptyList()
        return HomeCurator.buildShelves(
            provider = provider(),
            username = username.trim(),
            gateFilter = gateFilter,
            toIntegrationTrack = { it.toIntegrationTrack() },
        )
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
        return TrackIdCodec.buildTrackShareUrl(activeService, primaryArtist, cleanTitle)
    }

    override suspend fun recommendations(
        seedTracks: List<String>,
        seedArtists: List<String>,
        limit: Int,
    ): List<IntegrationTrack> {
        if (!isConfigured()) return emptyList()
        val p = provider()

        val decodedTracks = seedTracks.mapNotNull { TrackIdCodec.decodeTrackId(it) }.toMutableList()
        val decodedArtists = seedArtists.mapNotNull { TrackIdCodec.decodeArtistId(it) }.toMutableList()

        if (decodedTracks.isEmpty() && decodedArtists.isEmpty()) {
            val recent = gateFilter.filterTracks(
                p.getRecentTracks(username.trim(), limit = 10),
                p,
                maxResults = 3,
            )
            recent.forEach { decodedTracks += DecodedTrackSeed(it.artist, it.title, it.recordingMbid) }
        }

        val seedKeys = decodedTracks.map { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }.toSet()
        val candidates = mutableListOf<TasteTrack>()

        if (decodedTracks.isNotEmpty()) {
            val perSeedLimit = ((limit * 2) / decodedTracks.size).coerceIn(12, 35)
            val fromTracks = coroutineScope {
                decodedTracks.take(4).map { seed ->
                    async {
                        val similar = p.getSimilarTracks(seed.artist, seed.title, seed.mbid, limit = perSeedLimit)
                        if (similar.size >= 4) {
                            similar
                        } else {
                            val simArtists = p.getSimilarArtists(seed.artist, limit = 3)
                            val artistTracks = simArtists.flatMap { p.getArtistTopTracks(it.name, it.mbid, limit = 4) }
                            similar + artistTracks
                        }
                    }
                }.awaitAll().flatten()
            }
            candidates += fromTracks
        }

        if (decodedArtists.isNotEmpty()) {
            val fromArtists = coroutineScope {
                decodedArtists.take(4).map { seed ->
                    async {
                        val simArtists = p.getSimilarArtists(seed.artist, seed.mbid, limit = 5)
                        val simTracks = simArtists.flatMap { p.getArtistTopTracks(it.name, it.mbid, limit = 4) }
                        if (simTracks.isNotEmpty()) simTracks else p.getArtistTopTracks(seed.artist, seed.mbid, limit = 8)
                    }
                }.awaitAll().flatten()
            }
            candidates += fromArtists
        }

        if (candidates.isEmpty()) {
            candidates += p.getPersonalizedRecommendations(username.trim(), limit = (limit * 2).coerceAtMost(50))
        }
        if (candidates.isEmpty()) {
            candidates += p.getChartTopTracks(limit = (limit * 2).coerceAtMost(50))
        }

        val deduplicated = candidates
            .distinctBy { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }
            .filterNot { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" in seedKeys }

        val gated = gateFilter.filterTracks(deduplicated, p, maxResults = limit)
        return gated.map { it.toIntegrationTrack() }
    }

    override fun trimMemory() {
        providers.values.forEach { it.clearCaches() }
    }

    private fun applyFieldValues(values: Map<String, String>) {
        values[FIELD_SERVICE]?.let { activeService = TasteService.fromId(it) }
        values[FIELD_USERNAME]?.let { username = it.trim() }
        values[FIELD_API_KEY]?.let { apiKey = it.trim() }
        providers.values.forEach { it.configure(username, apiKey) }

        val gateEnabled = values[FIELD_GATE_LOFI_SLEEP]?.toBooleanStrictOrNull() ?: gateFilter.enabled
        val gateStats = values[FIELD_GATE_TOP_STATS]?.toBooleanStrictOrNull() ?: gateFilter.gateTopStatsAndShelves
        val customRaw = values[FIELD_CUSTOM_GATED_TAGS] ?: gateFilter.customTags.joinToString(",")
        gateFilter = MusicGateFilter(
            enabled = gateEnabled,
            gateTopStatsAndShelves = gateStats,
            customTagsRaw = customRaw,
        )
    }

    private fun TasteTrack.toIntegrationTrack(): IntegrationTrack = IntegrationTrack(
        id = TrackIdCodec.encodeTrackId(artist, title, recordingMbid),
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        artworkUrl = artworkUrl,
        shareUrl = url ?: TrackIdCodec.buildTrackShareUrl(activeService, artist, title, recordingMbid),
        playedAtMs = playedAtMs,
        sourceId = MODULE_ID,
    )

    private fun TasteArtist.toIntegrationArtist(): IntegrationArtist = IntegrationArtist(
        id = TrackIdCodec.encodeArtistId(name, mbid),
        name = name,
        artworkUrl = artworkUrl,
        shareUrl = url ?: TrackIdCodec.buildArtistShareUrl(activeService, name, mbid),
    )

    private fun storageKey(fieldId: String): String = "field_$fieldId"

    companion object {
        const val MODULE_ID = "tastefm"
        const val FIELD_SERVICE = "service"
        const val FIELD_USERNAME = "username"
        const val FIELD_API_KEY = "api_key"
        const val FIELD_GATE_LOFI_SLEEP = "gate_lofi_sleep"
        const val FIELD_GATE_TOP_STATS = "gate_top_stats"
        const val FIELD_CUSTOM_GATED_TAGS = "custom_gated_tags"
    }
}
