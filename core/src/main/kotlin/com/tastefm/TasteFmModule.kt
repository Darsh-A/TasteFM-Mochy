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
import com.mochyy.mochymusic.module.ModuleArt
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
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong

/**
 * TasteFM — Tunable multi-signal discovery & vibe algorithm for Mochy Home and Up Next Radio.
 * Connects to ListenBrainz, Last.fm, or Libre.fm and lets you tune exploration vs. familiarity,
 * boost preferred vibes/keywords (Instagram-style), curate chronotype- & weekend-aware
 * 5-block Time-of-Day vibes, weigh loved/disliked tracks, bias eras, sandwich familiar anchors,
 * and mute artists or gate Lo-fi & Sleep music.
 */
class TasteFmModule @JvmOverloads constructor(
    private val customProviders: Map<TasteService, TasteProvider>? = null,
) : ServiceIntegrationModule, ModuleFields, ModuleIdentity, ModuleArt {

    override val info = ModuleInfo(
        id = MODULE_ID,
        name = "TasteFM",
        version = "2.0.1",
        description = "Tunable recommendation algorithm supporting ListenBrainz, Last.fm & Libre.fm",
        apiVersion = MODULE_API_VERSION,
        sourceUrl = "https://github.com/Darsh-A/TasteFM-Mochy",
        author = "TasteFM",
    )

    override val icon: String? = ICON_URL

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Integration)

    override val category: String = "integrations"
    override val subcategory: String = "recommendations"
    override val flairs: List<String> = listOf("Tunable Algorithm", "ListenBrainz", "Last.fm / Libre.fm")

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
                    "Free & open-source — supports Tag Radio exploration, loves/dislikes, and only needs your username",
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
            description = "Choose which scrobble service provides your taste history and recommendations.",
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
            description = "Optional ListenBrainz user token (unlocks popularity top-tracks) or required Last.fm API key.",
        ),
        ModuleField(
            id = FIELD_DISCOVERY_MODE,
            label = "Discovery Balance",
            kind = FieldKind.Select,
            default = DiscoveryMode.BALANCED.id,
            options = DiscoveryMode.entries.map { mode ->
                StreamOption(
                    id = mode.id,
                    label = mode.label,
                    description = when (mode) {
                        DiscoveryMode.BALANCED -> "Blends familiar anchors, soundalikes, and fresh artists in an optimal sweet spot."
                        DiscoveryMode.FAMILIAR -> "Stays close to your core rotation, loved artists, and direct soundalikes."
                        DiscoveryMode.ADVENTUROUS -> "Pushes outside heavy rotation toward deeper cuts and lesser-known gems."
                        DiscoveryMode.DISCOVERY_ONLY -> "Filters out artists you already play so almost every pick is brand new."
                    },
                )
            },
            description = "Tune how aggressively TasteFM favors new discoveries over artists you already know.",
        ),
        ModuleField(
            id = FIELD_VIBE_FOCUS,
            label = "Vibe Focus",
            kind = FieldKind.Select,
            default = VibeFocus.AUTO.id,
            options = VibeFocus.entries.map { vibe ->
                StreamOption(
                    id = vibe.id,
                    label = vibe.label,
                    description = when (vibe) {
                        VibeFocus.AUTO -> "Follows your scrobble DNA and shifts naturally with the time of day."
                        VibeFocus.UPBEAT -> "Steers suggestions toward bright indie pop, synthpop, funk, and dance."
                        VibeFocus.CHILL_WARM -> "Prefers neo-soul, R&B, acoustic, and warm grooves."
                        VibeFocus.DREAMY -> "Emphasizes dream pop, shoegaze, synthwave, art pop, and atmospheric textures."
                        VibeFocus.HIGH_ENERGY -> "Leans into driving indie rock, electronic, alt-pop, and post-punk."
                    },
                )
            },
            description = "Set the sonic lens for your For You, Explore, and Up Next suggestions.",
        ),
        ModuleField(
            id = FIELD_BOOST_VIBES,
            label = "Boosted Vibes & Words (Like More)",
            kind = FieldKind.Text,
            default = "",
            hint = "e.g. synthpop, dream pop, city pop, acoustic",
            description = "Comma-separated genres, moods, keywords, or styles to prioritize across your feed and Up Next radio.",
        ),
        ModuleField(
            id = FIELD_ERA_PREFERENCE,
            label = "Era Focus",
            kind = FieldKind.Select,
            default = EraPreference.ANY.id,
            options = EraPreference.entries.map { era ->
                StreamOption(
                    id = era.id,
                    label = era.label,
                    description = when (era) {
                        EraPreference.ANY -> "Mixes releases from every decade without era bias."
                        EraPreference.RECENT -> "Prioritizes modern & recent releases (2018 onward)."
                        EraPreference.MODERN_2000S -> "Emphasizes 2000s and 2010s releases."
                        EraPreference.CLASSIC -> "Highlights pre-2000 catalog classics and retro cuts."
                    },
                )
            },
            description = "Bias recommendations toward a specific musical era using recording metadata.",
        ),
        ModuleField(
            id = FIELD_TOD_VIBE_MODE,
            label = "Time-of-Day Suggestions",
            kind = FieldKind.Select,
            default = TimeOfDayMode.HYBRID.id,
            options = TimeOfDayMode.entries.map { mode ->
                StreamOption(
                    id = mode.id,
                    label = mode.label,
                    description = when (mode) {
                        TimeOfDayMode.HYBRID -> "Combines your listening clock with weekday/weekend vibe curation."
                        TimeOfDayMode.UNIVERSAL_VIBE -> "Curates Morning, Afternoon, Evening, Night & After Hours vibes shaped by your taste."
                        TimeOfDayMode.PERSONAL_CLOCK -> "Only uses tracks and soundalikes from your own listening history at this hour."
                        TimeOfDayMode.OFF -> "Hide the Time-of-Day shelf from Home."
                    },
                )
            },
            description = "Control how Morning Lift, Afternoon Momentum, Evening Drift, Night Unwind, and After Hours are built.",
        ),
        ModuleField(
            id = FIELD_CHRONOTYPE,
            label = "Daily Clock / Chronotype",
            kind = FieldKind.Select,
            default = Chronotype.AUTO.id,
            options = Chronotype.entries.map { c ->
                StreamOption(
                    id = c.id,
                    label = c.label,
                    description = when (c) {
                        Chronotype.AUTO -> "Automatically infers whether your listening leans Night Owl or Early Bird from scrobble timestamps."
                        Chronotype.STANDARD -> "Uses your local wall-clock time as-is."
                        Chronotype.NIGHT_OWL -> "Shifts daytime and evening vibes 2 hours later for late sleepers."
                        Chronotype.EARLY_BIRD -> "Shifts daytime and evening vibes 2 hours earlier for early risers."
                    },
                )
            },
            description = "Aligns Time-of-Day vibes and adaptive exploration with your actual daily rhythm.",
        ),
        ModuleField(
            id = FIELD_REP_DECAY,
            label = "Repetition Control",
            kind = FieldKind.Select,
            default = RepetitionDecay.FRESH.id,
            options = RepetitionDecay.entries.map { rep ->
                StreamOption(
                    id = rep.id,
                    label = rep.label,
                    description = when (rep) {
                        RepetitionDecay.FRESH -> "Down-ranks songs and artists from your last 25-30 scrobbles for higher variety."
                        RepetitionDecay.MODERATE -> "Lets recent favorites resurface alongside new picks."
                    },
                )
            },
            description = "Reduce repeats of tracks you just played.",
        ),
        ModuleField(
            id = FIELD_ADAPTIVE_EXPLORATION,
            label = "Context-Adaptive Novelty",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Widen discovery during active afternoon & weekend hours, and lean slightly warmer/more familiar late at night.",
        ),
        ModuleField(
            id = FIELD_SANDWICH_FAMILIARITY,
            label = "Familiar Anchor Sandwich",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Weave trusted familiar tracks among new discoveries and smooth track-to-track transitions.",
        ),
        ModuleField(
            id = FIELD_GATE_LOFI_SLEEP,
            label = "Gate Lo-fi & Sleep Music",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Exclude lo-fi, chillhop, sleep, ambient noise, and meditation tracks from recommendations and Queue / Next Plays.",
        ),
        ModuleField(
            id = FIELD_GATE_TOP_STATS,
            label = "Gate Top Stats & Shelves",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Also apply gates to your Rotation, Favorites, and personalized shelves.",
        ),
        ModuleField(
            id = FIELD_CUSTOM_GATED_TAGS,
            label = "Blocked Vibes & Tags (Never Recommend)",
            kind = FieldKind.Text,
            default = "",
            hint = "e.g. asmr, rain, phonk, christmas",
            description = "Comma-separated tags or keywords the algorithm must completely exclude.",
        ),
        ModuleField(
            id = FIELD_MUTED_ARTISTS,
            label = "Muted Artists (Never Recommend)",
            kind = FieldKind.Text,
            default = "",
            hint = "e.g. Imagine Dragons, Artist Two",
            description = "Comma-separated artist names to permanently mute from Home, Top Stats, and Up Next without blocking their genre.",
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
        mutedArtistsRaw = "",
    )
        private set

    @Volatile
    internal var algoConfig: AlgorithmConfig = AlgorithmConfig()
        private set

    private val refreshCounter = AtomicLong(0L)
    private val recCache = CoalescingHttpCache<List<IntegrationTrack>>(
        maxEntries = 32,
        positiveTtlMs = 90_000L,
        negativeTtlMs = 20_000L,
    )

    @Volatile
    private var shelfCacheSignature: String = ""

    @Volatile
    private var shelfCacheExpiresAt: Long = 0L

    @Volatile
    private var shelfCacheValue: List<IntegrationShelf> = emptyList()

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
        invalidateShelfCache()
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
        invalidateShelfCache()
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
        invalidateShelfCache()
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
            planLabel = "${activeService.label} • ${algoConfig.discoveryMode.label.substringBefore(" — ")}",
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
        val effectiveLimit = limit.coerceAtMost(8)
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            (effectiveLimit + 4).coerceAtMost(20)
        } else {
            effectiveLimit
        }

        val (rawTracks, rawArtists) = coroutineScope {
            val tDef = async { withTimeoutOrNull(4_500L) { p.getTopTracks(user, timeRange, fetchLimit) }.orEmpty() }
            val aDef = async { withTimeoutOrNull(4_500L) { p.getTopArtists(user, timeRange, fetchLimit) }.orEmpty() }
            tDef.await() to aDef.await()
        }

        val tracks = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(rawTracks, p, maxResults = effectiveLimit)
        } else {
            rawTracks.filterNot { gateFilter.isMutedArtist(it.artist) }.take(effectiveLimit)
        }

        val artists = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterArtists(rawArtists, p, maxResults = effectiveLimit)
        } else {
            rawArtists.filterNot { gateFilter.isMutedArtist(it.name) }.take(effectiveLimit)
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
        val effectiveLimit = limit.coerceAtMost(16)
        val fetchLimit = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            (effectiveLimit * 2).coerceAtMost(32)
        } else {
            effectiveLimit
        }
        val raw = withTimeoutOrNull(4_000L) { p.getRecentTracks(username.trim(), fetchLimit) }.orEmpty()
        val filtered = if (gateFilter.enabled && gateFilter.gateTopStatsAndShelves) {
            gateFilter.filterTracks(raw, p, maxResults = effectiveLimit)
        } else {
            raw.filterNot { gateFilter.isMutedArtist(it.artist) }.take(effectiveLimit)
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
        val user = username.trim()
        val now = System.currentTimeMillis()
        val zonedNow = ZonedDateTime.now(ZoneId.systemDefault())
        val currentHour = zonedNow.hour
        val isWeekend = zonedNow.dayOfWeek == DayOfWeek.SATURDAY || zonedNow.dayOfWeek == DayOfWeek.SUNDAY
        val signature = buildConfigSignature(user, currentHour, isWeekend)
        if (signature == shelfCacheSignature && now < shelfCacheExpiresAt && shelfCacheValue.isNotEmpty()) {
            return shelfCacheValue
        }

        val jitterSeed = refreshCounter.incrementAndGet() * 2654435761L + (now / 60_000L)
        val shelves = HomeCurator.buildShelves(
            provider = provider(),
            username = user,
            gateFilter = gateFilter,
            config = algoConfig,
            currentHour = currentHour,
            isWeekend = isWeekend,
            jitterSeed = jitterSeed,
            toIntegrationTrack = { it.toIntegrationTrack() },
        )
        if (shelves.isNotEmpty()) {
            shelfCacheSignature = signature
            shelfCacheExpiresAt = now + SHELF_CACHE_TTL_MS
            shelfCacheValue = shelves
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
        return TrackIdCodec.buildTrackShareUrl(activeService, primaryArtist, cleanTitle)
    }

    override suspend fun recommendations(
        seedTracks: List<String>,
        seedArtists: List<String>,
        limit: Int,
    ): List<IntegrationTrack> {
        if (!isConfigured()) return emptyList()
        val p = provider()
        val user = username.trim()
        val effectiveLimit = if (limit <= 15) limit.coerceAtMost(7) else limit
        val zoneId = ZoneId.systemDefault()
        val zonedNow = ZonedDateTime.now(zoneId)
        val rawHour = zonedNow.hour
        val isWeekend = zonedNow.dayOfWeek == DayOfWeek.SATURDAY || zonedNow.dayOfWeek == DayOfWeek.SUNDAY
        val recCacheKey = "${buildConfigSignature(user, rawHour, isWeekend)}|t=${seedTracks.joinToString(",")}|a=${seedArtists.joinToString(",")}|l=$effectiveLimit"

        return recCache.getOrFetch(recCacheKey) {
            computeRecommendations(
                p = p,
                user = user,
                seedTracks = seedTracks,
                seedArtists = seedArtists,
                effectiveLimit = effectiveLimit,
                zoneId = zoneId,
                rawHour = rawHour,
                isWeekend = isWeekend,
            )
        }.orEmpty()
    }

    private suspend fun computeRecommendations(
        p: TasteProvider,
        user: String,
        seedTracks: List<String>,
        seedArtists: List<String>,
        effectiveLimit: Int,
        zoneId: ZoneId,
        rawHour: Int,
        isWeekend: Boolean,
    ): List<IntegrationTrack> {
        val cleanBoosts = TasteAlgorithm.cleanBoostedWords(algoConfig, gateFilter)

        val decodedTracks = seedTracks.mapNotNull { TrackIdCodec.decodeTrackId(it) }.toMutableList()
        val decodedArtists = seedArtists.mapNotNull { TrackIdCodec.decodeArtistId(it) }.toMutableList()

        // Fetch cached recent, top artists, and explicit loved/disliked feedback concurrently
        val (recentRaw, topArtistsRaw, lovedRaw, dislikedRaw) = coroutineScope {
            val rDef = async { withTimeoutOrNull(3_500L) { p.getRecentTracks(user, limit = 30) }.orEmpty() }
            val aDef = async { withTimeoutOrNull(3_500L) { p.getTopArtists(user, "short_term", limit = 8) }.orEmpty() }
            val lDef = async { withTimeoutOrNull(2_500L) { p.getLovedTracks(user, limit = 15) }.orEmpty() }
            val dDef = async { withTimeoutOrNull(2_500L) { p.getDislikedTracks(user, limit = 25) }.orEmpty() }
            Quad(rDef.await(), aDef.await(), lDef.await(), dDef.await())
        }

        val shiftHours = TasteAlgorithm.detectChronotypeShiftHours(algoConfig.chronotype, recentRaw, zoneId)
        val effectiveHour = TasteAlgorithm.effectiveHour(rawHour, shiftHours)
        val period = DayPeriod.fromHour(effectiveHour)
        val todTags = if (algoConfig.todMode != TimeOfDayMode.OFF) {
            TasteAlgorithm.activeTodVibeTags(period, isWeekend, algoConfig, gateFilter)
        } else {
            emptyList()
        }

        val profile = TasteProfile.build(
            recentTracks = recentRaw,
            topArtists = topArtistsRaw,
            artistTagsMap = emptyMap(),
            currentPeriod = period,
            zoneId = zoneId,
            gateFilter = gateFilter,
            lovedTracks = lovedRaw,
            dislikedTracks = dislikedRaw,
            effectiveClockHourOffset = shiftHours,
        )

        if (decodedTracks.isEmpty() && decodedArtists.isEmpty()) {
            val fallbackRecent = (recentRaw + lovedRaw)
                .filterNot { gateFilter.isGatedByMetadata(it.title, it.artist, it.album) }
                .filterNot { trackKey(it.artist, it.title) in profile.dislikedTrackKeys }
                .distinctBy { normalizeKey(it.artist) }
                .take(3)
            fallbackRecent.forEach { decodedTracks += DecodedTrackSeed(it.artist, it.title, it.recordingMbid) }
        }

        val seedKeys = decodedTracks.map { trackKey(it.artist, it.title) }.toSet()
        val pool = mutableListOf<Pair<CandidateSource, List<TasteTrack>>>()

        coroutineScope {
            val trackJobs = decodedTracks.take(3).map { seed ->
                async {
                    withTimeoutOrNull(4_000L) {
                        val similar = p.getSimilarTracks(seed.artist, seed.title, seed.mbid, limit = 16)
                        if (similar.size >= 4) {
                            similar
                        } else {
                            val simArtists = p.getSimilarArtists(seed.artist, limit = 3)
                            val artistTracks = simArtists.flatMap { p.getArtistTopTracks(it.name, it.mbid, limit = 4) }
                            similar + artistTracks
                        }
                    }.orEmpty()
                }
            }
            val artistJobs = decodedArtists.take(3).map { seed ->
                async {
                    withTimeoutOrNull(4_000L) {
                        val simArtists = p.getSimilarArtists(seed.artist, seed.mbid, limit = 4)
                        val simTracks = simArtists.take(3).map { a ->
                            async { p.getArtistTopTracks(a.name, a.mbid, limit = 4) }
                        }.awaitAll().flatten()
                        if (simTracks.isNotEmpty()) simTracks else p.getArtistTopTracks(seed.artist, seed.mbid, limit = 8)
                    }.orEmpty()
                }
            }
            val boostJob = async {
                if (cleanBoosts.isEmpty()) emptyList()
                else withTimeoutOrNull(3_500L) {
                    p.getTracksByTags(
                        tags = cleanBoosts,
                        popBegin = algoConfig.discoveryMode.popBegin,
                        popEnd = algoConfig.discoveryMode.popEnd,
                        limit = 12,
                    )
                }.orEmpty()
            }
            val vibeJob = async {
                val queryTags = (algoConfig.vibeFocus.tags + todTags).distinct().take(3)
                if (queryTags.isEmpty() || (algoConfig.discoveryMode == DiscoveryMode.FAMILIAR && decodedTracks.isNotEmpty())) {
                    emptyList()
                } else {
                    withTimeoutOrNull(3_500L) {
                        p.getTracksByTags(
                            tags = queryTags,
                            popBegin = algoConfig.discoveryMode.popBegin,
                            popEnd = algoConfig.discoveryMode.popEnd,
                            limit = 10,
                        )
                    }.orEmpty()
                }
            }

            val fromTracks = trackJobs.awaitAll().flatten()
            val fromArtists = artistJobs.awaitAll().flatten()
            val fromBoosts = boostJob.await()
            val fromVibes = vibeJob.await()

            if (fromTracks.isNotEmpty()) pool += CandidateSource.SIMILAR_TRACK to fromTracks
            if (fromArtists.isNotEmpty()) pool += CandidateSource.SIMILAR_ARTIST to fromArtists
            if (fromBoosts.isNotEmpty()) pool += CandidateSource.BOOSTED_TAG to fromBoosts
            if (fromVibes.isNotEmpty()) pool += CandidateSource.TOD_VIBE to fromVibes
        }

        if (pool.sumOf { it.second.size } < 6) {
            val cf = withTimeoutOrNull(3_500L) { p.getPersonalizedRecommendations(user, limit = 16) }.orEmpty()
            if (cf.isNotEmpty()) pool += CandidateSource.CF_RECOMMENDATION to cf
        }
        if (pool.sumOf { it.second.size } < 6) {
            val charts = withTimeoutOrNull(3_000L) { p.getChartTopTracks(limit = 16) }.orEmpty()
            if (charts.isNotEmpty()) pool += CandidateSource.CHART_FALLBACK to charts
        }

        val bestSourceByKey = LinkedHashMap<String, CandidateSource>()
        val uniqueCandidates = mutableListOf<TasteTrack>()
        for ((src, tracks) in pool) {
            for (t in tracks) {
                val tk = trackKey(t.artist, t.title)
                if (tk in seedKeys || tk in profile.dislikedTrackKeys) continue
                val prev = bestSourceByKey[tk]
                if (prev == null) {
                    bestSourceByKey[tk] = src
                    uniqueCandidates += t
                } else if (src.baseWeight > prev.baseWeight) {
                    bestSourceByKey[tk] = src
                }
            }
        }
        if (uniqueCandidates.isEmpty()) return emptyList()

        val gated = gateFilter.filterTracks(uniqueCandidates, p, maxResults = (effectiveLimit * 2).coerceAtMost(45))
        if (gated.isEmpty()) return emptyList()

        val activeVibeSet = (algoConfig.vibeFocus.tags + todTags).toSet()
        val queueJitter = Instant.now().epochSecond / 90L
        val scored = gated.map { t ->
            val src = bestSourceByKey[trackKey(t.artist, t.title)] ?: CandidateSource.SIMILAR_TRACK
            CandidateTrack(
                track = t,
                source = src,
                score = TasteAlgorithm.scoreCandidate(
                    track = t,
                    source = src,
                    profile = profile,
                    config = algoConfig,
                    activeBoostWords = cleanBoosts,
                    activeVibeTags = activeVibeSet,
                    period = period,
                    isWeekend = isWeekend,
                    applySessionWeight = true,
                    jitterSeed = queueJitter,
                ),
            )
        }

        val picked = TasteAlgorithm.selectDiverse(
            scored = scored,
            seenTrackKeys = HashSet(),
            max = effectiveLimit,
            maxPerArtist = 2,
            excludeKnownArtists = algoConfig.discoveryMode == DiscoveryMode.DISCOVERY_ONLY,
            profile = profile,
            sandwichFamiliarity = algoConfig.sandwichFamiliarity,
            discoveryMode = algoConfig.discoveryMode,
            smoothFlow = true,
        )
        return picked.map { it.toIntegrationTrack() }
    }

    override fun trimMemory() {
        invalidateShelfCache()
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
        val mutedRaw = values[FIELD_MUTED_ARTISTS] ?: gateFilter.mutedArtists.joinToString(",")
        gateFilter = MusicGateFilter(
            enabled = gateEnabled,
            gateTopStatsAndShelves = gateStats,
            customTagsRaw = customRaw,
            mutedArtistsRaw = mutedRaw,
        )

        val discovery = values[FIELD_DISCOVERY_MODE]?.let { DiscoveryMode.fromId(it) } ?: algoConfig.discoveryMode
        val vibe = values[FIELD_VIBE_FOCUS]?.let { VibeFocus.fromId(it) } ?: algoConfig.vibeFocus
        val tod = values[FIELD_TOD_VIBE_MODE]?.let { TimeOfDayMode.fromId(it) } ?: algoConfig.todMode
        val chronotype = values[FIELD_CHRONOTYPE]?.let { Chronotype.fromId(it) } ?: algoConfig.chronotype
        val era = values[FIELD_ERA_PREFERENCE]?.let { EraPreference.fromId(it) } ?: algoConfig.eraPreference
        val rep = values[FIELD_REP_DECAY]?.let { RepetitionDecay.fromId(it) } ?: algoConfig.repDecay
        val adaptive = values[FIELD_ADAPTIVE_EXPLORATION]?.toBooleanStrictOrNull() ?: algoConfig.adaptiveExploration
        val sandwich = values[FIELD_SANDWICH_FAMILIARITY]?.toBooleanStrictOrNull() ?: algoConfig.sandwichFamiliarity
        val boostRaw = values[FIELD_BOOST_VIBES] ?: algoConfig.boostVibesRaw
        algoConfig = AlgorithmConfig(
            discoveryMode = discovery,
            vibeFocus = vibe,
            todMode = tod,
            chronotype = chronotype,
            eraPreference = era,
            repDecay = rep,
            adaptiveExploration = adaptive,
            sandwichFamiliarity = sandwich,
            boostVibesRaw = boostRaw,
        )
    }

    private fun buildConfigSignature(user: String, hour: Int, isWeekend: Boolean): String =
        listOf(
            activeService.id,
            user,
            hour.toString(),
            isWeekend.toString(),
            algoConfig.discoveryMode.id,
            algoConfig.vibeFocus.id,
            algoConfig.todMode.id,
            algoConfig.chronotype.id,
            algoConfig.eraPreference.id,
            algoConfig.repDecay.id,
            algoConfig.adaptiveExploration.toString(),
            algoConfig.sandwichFamiliarity.toString(),
            algoConfig.boostVibesRaw,
            gateFilter.enabled.toString(),
            gateFilter.gateTopStatsAndShelves.toString(),
            gateFilter.customTags.joinToString(","),
            gateFilter.mutedArtists.joinToString(","),
        ).joinToString("|")

    private fun invalidateShelfCache() {
        shelfCacheSignature = ""
        shelfCacheExpiresAt = 0L
        shelfCacheValue = emptyList()
        recCache.clear()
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

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        const val MODULE_ID = "tastefm"
        const val ICON_URL = "https://raw.githubusercontent.com/Darsh-A/TasteFM-Mochy/main/assets/tastefm_icon.png"
        const val FIELD_SERVICE = "service"
        const val FIELD_USERNAME = "username"
        const val FIELD_API_KEY = "api_key"
        const val FIELD_DISCOVERY_MODE = "discovery_mode"
        const val FIELD_VIBE_FOCUS = "vibe_focus"
        const val FIELD_BOOST_VIBES = "boost_vibes"
        const val FIELD_ERA_PREFERENCE = "era_preference"
        const val FIELD_TOD_VIBE_MODE = "tod_vibe_mode"
        const val FIELD_CHRONOTYPE = "chronotype"
        const val FIELD_REP_DECAY = "rep_decay"
        const val FIELD_ADAPTIVE_EXPLORATION = "adaptive_exploration"
        const val FIELD_SANDWICH_FAMILIARITY = "sandwich_familiarity"
        const val FIELD_GATE_LOFI_SLEEP = "gate_lofi_sleep"
        const val FIELD_GATE_TOP_STATS = "gate_top_stats"
        const val FIELD_CUSTOM_GATED_TAGS = "custom_gated_tags"
        const val FIELD_MUTED_ARTISTS = "muted_artists"
        private const val SHELF_CACHE_TTL_MS = 60_000L
    }
}
