package com.tastefm

import com.mochyy.mochymusic.module.IntegrationShelf
import com.mochyy.mochymusic.module.IntegrationTrack
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Fast, parallel Home shelf curator powered by [TasteAlgorithm].
 * Combines collaborative filtering, soundalike expansion, ListenBrainz/Last.fm loved & disliked feedback,
 * Instagram-style keyword/tag boosting, 5-block chronotype-aware circadian vibes,
 * era filtering, and Spotify-style sandwich anchoring in one batched pass.
 */
object HomeCurator {

    suspend fun buildShelves(
        provider: TasteProvider,
        username: String,
        gateFilter: MusicGateFilter,
        config: AlgorithmConfig = AlgorithmConfig(),
        currentHour: Int = Instant.now().atZone(ZoneId.systemDefault()).hour,
        isWeekend: Boolean = ZonedDateTime.now(ZoneId.systemDefault()).dayOfWeek.let {
            it == DayOfWeek.SATURDAY || it == DayOfWeek.SUNDAY
        },
        jitterSeed: Long = 0L,
        zoneId: ZoneId = ZoneId.systemDefault(),
        toIntegrationTrack: (TasteTrack) -> IntegrationTrack,
    ): List<IntegrationShelf> {
        val cleanBoosts = TasteAlgorithm.cleanBoostedWords(config, gateFilter)

        // Phase 1: Parallel fetch of core user signals (coalesced with topStats / history / queue)
        val (recentRaw, shortArtistsRaw, cfRecsRaw, lovedRaw, dislikedRaw) = coroutineScope {
            val recentDef = async {
                withTimeoutOrNull(4_500L) { provider.getRecentTracks(username, limit = 50) }.orEmpty()
            }
            val artistsDef = async {
                withTimeoutOrNull(4_500L) { provider.getTopArtists(username, "short_term", limit = 8) }.orEmpty()
            }
            val cfDef = async {
                withTimeoutOrNull(4_000L) { provider.getPersonalizedRecommendations(username, limit = 16) }.orEmpty()
            }
            val lovedDef = async {
                withTimeoutOrNull(3_000L) { provider.getLovedTracks(username, limit = 15) }.orEmpty()
            }
            val dislikedDef = async {
                withTimeoutOrNull(3_000L) { provider.getDislikedTracks(username, limit = 25) }.orEmpty()
            }
            Quintuple(
                recentDef.await(),
                artistsDef.await(),
                cfDef.await(),
                lovedDef.await(),
                dislikedDef.await(),
            )
        }

        val shiftHours = TasteAlgorithm.detectChronotypeShiftHours(config.chronotype, recentRaw, zoneId)
        val effectiveHour = TasteAlgorithm.effectiveHour(currentHour, shiftHours)
        val period = DayPeriod.fromHour(effectiveHour)
        val todTags = TasteAlgorithm.activeTodVibeTags(period, isWeekend, config, gateFilter)

        // Gate seed artists + collect their tags in one fast batch pass for TasteProfile
        val topCleanArtists = gateFilter.filterArtists(shortArtistsRaw, provider, maxResults = 6)
        val artistTagsMap = HashMap<String, List<TasteTag>>()
        if (topCleanArtists.isNotEmpty()) {
            val batched = withTimeoutOrNull(2_500L) {
                provider.getArtistTagsBatch(topCleanArtists)
            }.orEmpty()
            batched.forEach { (key, tags) -> if (tags.isNotEmpty()) artistTagsMap[key] = tags }

            val missingForProfile = topCleanArtists.filter { normalizeKey(it.name) !in artistTagsMap }
            val maxSingleChecks = if (provider.service == TasteService.LISTENBRAINZ) 2 else missingForProfile.size
            if (missingForProfile.isNotEmpty() && maxSingleChecks > 0) {
                withTimeoutOrNull(2_000L) {
                    coroutineScope {
                        missingForProfile.take(maxSingleChecks).map { artist ->
                            async {
                                normalizeKey(artist.name) to provider.getArtistTags(artist.name, artist.mbid)
                            }
                        }.awaitAll()
                    }
                }?.forEach { (key, tags) ->
                    if (tags.isNotEmpty()) artistTagsMap[key] = tags
                }
            }
        }

        val profile = TasteProfile.build(
            recentTracks = recentRaw,
            topArtists = topCleanArtists,
            artistTagsMap = artistTagsMap,
            currentPeriod = period,
            zoneId = zoneId,
            gateFilter = gateFilter,
            lovedTracks = lovedRaw,
            dislikedTracks = dislikedRaw,
            effectiveClockHourOffset = shiftHours,
        )

        val cleanLovedSeeds = lovedRaw
            .filterNot { gateFilter.isGatedByMetadata(it.title, it.artist, it.album) }
            .distinctBy { normalizeKey(it.artist) }

        val cleanRecentSeeds = (cleanLovedSeeds + recentRaw)
            .filterNot { gateFilter.isGatedByMetadata(it.title, it.artist, it.album) }
            .filterNot { trackKey(it.artist, it.title) in profile.dislikedTrackKeys }
            .filterNot { seed ->
                val tags = artistTagsMap[normalizeKey(seed.artist)].orEmpty()
                gateFilter.isGatedByTags(tags)
            }
            .distinctBy { normalizeKey(it.artist) }

        val periodClockTracks = recentRaw.filter { track ->
            val ts = track.playedAtMs ?: return@filter false
            val rawHour = Instant.ofEpochMilli(ts).atZone(zoneId).hour
            val shifted = TasteAlgorithm.effectiveHour(rawHour, shiftHours)
            DayPeriod.fromHour(shifted) == period
        }.filterNot {
            gateFilter.isGatedByMetadata(it.title, it.artist, it.album) ||
                trackKey(it.artist, it.title) in profile.dislikedTrackKeys
        }.distinctBy { trackKey(it.artist, it.title) }
            .take(10)

        val topUserGenres = profile.topTasteTags.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(3)
        val vibeTags = config.vibeFocus.tags.filterNot { t ->
            gateFilter.isGatedByTags(listOf(TasteTag(t, 100)))
        }
        val exploreTags = (vibeTags + topUserGenres).distinct().take(3)

        val slotRotation = currentHour / 3
        val preferredArtists = topCleanArtists.filter { !it.mbid.isNullOrBlank() }.ifEmpty { topCleanArtists }
        val anchorArtist = preferredArtists.getOrNull(
            if (preferredArtists.isNotEmpty()) slotRotation % preferredArtists.size else 0,
        )
        val preferredTracks = cleanRecentSeeds.filter { !it.recordingMbid.isNullOrBlank() }.ifEmpty { cleanRecentSeeds }
        val anchorTrack = preferredTracks.getOrNull(
            if (preferredTracks.isNotEmpty()) slotRotation % preferredTracks.size else 0,
        )

        // Phase 2: Single parallel candidate-generation fan-out
        val pool = mutableListOf<Pair<CandidateSource, List<TasteTrack>>>()
        if (cfRecsRaw.isNotEmpty()) {
            pool += CandidateSource.CF_RECOMMENDATION to cfRecsRaw
        }
        if (periodClockTracks.isNotEmpty() &&
            (config.todMode == TimeOfDayMode.HYBRID || config.todMode == TimeOfDayMode.PERSONAL_CLOCK)
        ) {
            pool += CandidateSource.USER_CLOCK to periodClockTracks
        }

        val generated = coroutineScope {
            val boostDef = async {
                if (cleanBoosts.isEmpty()) emptyList()
                else withTimeoutOrNull(4_000L) {
                    provider.getTracksByTags(
                        tags = cleanBoosts,
                        popBegin = config.discoveryMode.popBegin,
                        popEnd = config.discoveryMode.popEnd,
                        limit = 16,
                    )
                }.orEmpty()
            }
            val exploreTagDef = async {
                if (exploreTags.isEmpty()) emptyList()
                else withTimeoutOrNull(4_000L) {
                    provider.getTracksByTags(
                        tags = exploreTags,
                        popBegin = config.discoveryMode.popBegin,
                        popEnd = config.discoveryMode.popEnd,
                        limit = 16,
                    )
                }.orEmpty()
            }
            val todVibeDef = async {
                if (config.todMode != TimeOfDayMode.HYBRID && config.todMode != TimeOfDayMode.UNIVERSAL_VIBE) {
                    emptyList()
                } else {
                    withTimeoutOrNull(4_000L) {
                        provider.getTracksByTags(
                            tags = todTags,
                            popBegin = config.discoveryMode.popBegin,
                            popEnd = config.discoveryMode.popEnd,
                            limit = 14,
                        )
                    }.orEmpty()
                }
            }
            val simArtistDef = async {
                if (anchorArtist == null) emptyList()
                else withTimeoutOrNull(4_500L) {
                    val simArtists = provider.getSimilarArtists(anchorArtist.name, anchorArtist.mbid, limit = 4)
                    val targetArtists = if (config.discoveryMode == DiscoveryMode.DISCOVERY_ONLY || config.discoveryMode == DiscoveryMode.ADVENTUROUS) {
                        simArtists.filter { (profile.artistFamiliarity[normalizeKey(it.name)] ?: 0.0) < 0.25 }
                            .ifEmpty { simArtists }
                    } else {
                        simArtists
                    }
                    targetArtists.take(3).map { a ->
                        async { provider.getArtistTopTracks(a.name, a.mbid, limit = 4) }
                    }.awaitAll().flatten()
                }.orEmpty()
            }
            val simTrackDef = async {
                val trackSeed = if (config.todMode == TimeOfDayMode.PERSONAL_CLOCK && periodClockTracks.isNotEmpty()) {
                    periodClockTracks.first()
                } else {
                    anchorTrack
                }
                if (trackSeed == null) emptyList()
                else withTimeoutOrNull(4_000L) {
                    provider.getSimilarTracks(trackSeed.artist, trackSeed.title, trackSeed.recordingMbid, limit = 14)
                }.orEmpty()
            }
            listOf(
                CandidateSource.BOOSTED_TAG to boostDef.await(),
                CandidateSource.VIBE_LENS to exploreTagDef.await(),
                CandidateSource.TOD_VIBE to todVibeDef.await(),
                CandidateSource.SIMILAR_ARTIST to simArtistDef.await(),
                CandidateSource.SIMILAR_TRACK to simTrackDef.await(),
            )
        }
        pool += generated

        if (pool.sumOf { it.second.size } < 8) {
            val charts = withTimeoutOrNull(3_000L) { provider.getChartTopTracks(limit = 14) }.orEmpty()
            if (charts.isNotEmpty()) pool += CandidateSource.CHART_FALLBACK to charts
        }

        // Preserve best CandidateSource per distinct track while excluding explicitly disliked tracks
        val bestSourceByKey = LinkedHashMap<String, CandidateSource>()
        val uniqueCandidates = mutableListOf<TasteTrack>()
        for ((src, tracks) in pool) {
            for (t in tracks) {
                val tk = trackKey(t.artist, t.title)
                if (tk in profile.dislikedTrackKeys) continue
                val existingSrc = bestSourceByKey[tk]
                if (existingSrc == null) {
                    bestSourceByKey[tk] = src
                    uniqueCandidates += t
                } else if (src.baseWeight > existingSrc.baseWeight) {
                    bestSourceByKey[tk] = src
                }
            }
        }
        if (uniqueCandidates.isEmpty()) return emptyList()

        // Phase 3: Single batched gate check across all candidates
        val gatedCandidates = gateFilter.filterTracks(uniqueCandidates, provider, maxResults = 70)
        if (gatedCandidates.isEmpty()) return emptyList()

        val activeVibeTagSet = (vibeTags + todTags).toSet()
        val scoredAll = gatedCandidates.map { track ->
            val tk = trackKey(track.artist, track.title)
            val src = bestSourceByKey[tk] ?: CandidateSource.VIBE_LENS
            val s = TasteAlgorithm.scoreCandidate(
                track = track,
                source = src,
                profile = profile,
                config = config,
                activeBoostWords = cleanBoosts,
                activeVibeTags = activeVibeTagSet,
                period = period,
                isWeekend = isWeekend,
                applySessionWeight = false,
                jitterSeed = jitterSeed,
                artistTagsLookup = { ak ->
                    artistTagsMap[ak]?.map { it.name.trim().lowercase() }.orEmpty()
                },
            )
            CandidateTrack(track = track, source = src, score = s)
        }

        data class ShelfPlan(
            val id: String,
            val title: String,
            val subtitle: String,
            val candidates: List<CandidateTrack>,
            val excludeKnownArtists: Boolean = config.discoveryMode == DiscoveryMode.DISCOVERY_ONLY,
            val sandwichAnchors: Boolean = false,
            val maxPerArtist: Int = 1,
            val maxTracks: Int = 5,
        )

        val plans = mutableListOf<ShelfPlan>()

        // Plan 1: Picked For You (supports Sandwich Strategy for familiarity + trust)
        val forYouPool = scoredAll.filter { it.source != CandidateSource.TOD_VIBE || config.todMode == TimeOfDayMode.OFF }
            .ifEmpty { scoredAll }
        plans += ShelfPlan(
            id = "tfm_for_you",
            title = "Picked For You",
            subtitle = buildString {
                append(config.discoveryMode.label.substringBefore(" — "))
                if (cleanBoosts.isNotEmpty()) append(" • +${cleanBoosts.take(2).joinToString(", ")}")
            },
            candidates = forYouPool,
            sandwichAnchors = config.sandwichFamiliarity &&
                config.discoveryMode != DiscoveryMode.DISCOVERY_ONLY &&
                config.discoveryMode != DiscoveryMode.FAMILIAR,
        )

        // Plan 2: Explore & Discover (pure unfamiliar artists)
        val explorePool = scoredAll.filter {
            it.source in setOf(
                CandidateSource.VIBE_LENS,
                CandidateSource.BOOSTED_TAG,
                CandidateSource.SIMILAR_ARTIST,
                CandidateSource.SIMILAR_TRACK,
                CandidateSource.CF_RECOMMENDATION,
            )
        }.ifEmpty { scoredAll }
        val exploreTitle = when (config.discoveryMode) {
            DiscoveryMode.FAMILIAR -> "Sounds Like Home"
            DiscoveryMode.BALANCED -> "Explore New Artists"
            DiscoveryMode.ADVENTUROUS -> "Hidden Gems & Deep Cuts"
            DiscoveryMode.DISCOVERY_ONLY -> "Uncharted For You"
        }
        plans += ShelfPlan(
            id = "tfm_explore",
            title = exploreTitle,
            subtitle = if (exploreTags.isNotEmpty()) {
                "Guided by ${exploreTags.take(2).joinToString(" & ")}"
            } else {
                "Fresh artists beyond your usual rotation"
            },
            candidates = explorePool,
            excludeKnownArtists = true,
        )

        // Plan 3: 5-Block Diurnal Time-of-Day Shelf
        if (config.todMode != TimeOfDayMode.OFF) {
            val todPool = when (config.todMode) {
                TimeOfDayMode.UNIVERSAL_VIBE -> scoredAll.filter {
                    it.source == CandidateSource.TOD_VIBE || it.source == CandidateSource.VIBE_LENS
                }
                TimeOfDayMode.PERSONAL_CLOCK -> scoredAll.filter {
                    it.source == CandidateSource.USER_CLOCK || it.source == CandidateSource.SIMILAR_TRACK
                }
                TimeOfDayMode.HYBRID -> scoredAll.filter {
                    it.source == CandidateSource.TOD_VIBE || it.source == CandidateSource.USER_CLOCK || it.source == CandidateSource.SIMILAR_TRACK
                }
                TimeOfDayMode.OFF -> emptyList()
            }
            if (todPool.isNotEmpty()) {
                val todSubtitle = when (config.todMode) {
                    TimeOfDayMode.UNIVERSAL_VIBE -> period.universalSubtitle
                    TimeOfDayMode.HYBRID -> period.hybridSubtitle
                    TimeOfDayMode.PERSONAL_CLOCK -> period.clockSubtitle
                    TimeOfDayMode.OFF -> ""
                }
                plans += ShelfPlan(
                    id = "tfm_tod_${period.name.lowercase()}",
                    title = period.shelfTitle,
                    subtitle = todSubtitle,
                    candidates = todPool,
                    sandwichAnchors = config.sandwichFamiliarity && config.todMode == TimeOfDayMode.HYBRID,
                )
            }
        }

        // Plan 4: Boosted Vibes / Genre Focus
        val boostOrGenrePool = if (cleanBoosts.isNotEmpty()) {
            scoredAll.map { cand ->
                if (cand.source == CandidateSource.BOOSTED_TAG) cand.copy(score = cand.score + 8.0) else cand
            }
        } else {
            scoredAll.map { cand ->
                if (cand.source == CandidateSource.VIBE_LENS || cand.source == CandidateSource.SIMILAR_ARTIST) {
                    cand.copy(score = cand.score + 4.0)
                } else {
                    cand
                }
            }
        }
        val focusTitle = when {
            cleanBoosts.isNotEmpty() -> "More Like ${titleCase(cleanBoosts.first())}"
            config.vibeFocus != VibeFocus.AUTO -> config.vibeFocus.label.substringBefore(" — ")
            topUserGenres.isNotEmpty() -> "${titleCase(topUserGenres.first())} Mix"
            else -> "Soundalike Mix"
        }
        val focusSub = when {
            cleanBoosts.isNotEmpty() -> "Boosted by: ${cleanBoosts.take(3).joinToString(", ")}"
            config.eraPreference != EraPreference.ANY -> "${config.eraPreference.label} • ${provider.service.label}"
            else -> "Tailored to your ${provider.service.label} taste profile"
        }
        plans += ShelfPlan(
            id = "tfm_focus",
            title = focusTitle,
            subtitle = focusSub,
            candidates = boostOrGenrePool,
        )

        // Round-robin allocation across all planned shelves with Sandwich anchoring & Smooth Flow
        val seenAcrossShelves = HashSet<String>()
        val picksPerShelf = plans.map { mutableListOf<TasteTrack>() }
        val artistCountsPerShelf = plans.map { HashMap<String, Int>() }
        val rankedPools = plans.map { plan ->
            val sorted = plan.candidates.sortedByDescending { it.score }
            val filtered = if (plan.excludeKnownArtists) {
                sorted.filter { (profile.artistFamiliarity[normalizeKey(it.track.artist)] ?: 0.0) < 0.15 }
                    .ifEmpty { sorted }
            } else {
                sorted
            }
            filtered.toMutableList()
        }

        val sandwichSlots = setOf(1, 5)
        val maxRounds = plans.maxOfOrNull { it.maxTracks } ?: 0
        for (round in 0 until maxRounds) {
            for (i in plans.indices) {
                val plan = plans[i]
                val picked = picksPerShelf[i]
                if (picked.size >= plan.maxTracks) continue
                val poolForShelf = rankedPools[i]
                poolForShelf.removeAll { trackKey(it.track.artist, it.track.title) in seenAcrossShelves }
                if (poolForShelf.isEmpty()) continue

                val prevTrack = picked.lastOrNull()
                val chosenIdx = TasteAlgorithm.chooseNextCandidateIndex(
                    remaining = poolForShelf,
                    artistCounts = artistCountsPerShelf[i],
                    maxPerArtist = plan.maxPerArtist,
                    prevArtist = prevTrack?.let { normalizeKey(it.artist) },
                    prevTags = prevTrack?.tags?.map { normalizeKey(it.name) }?.toSet().orEmpty(),
                    prevYear = prevTrack?.releaseYear,
                    smoothFlow = true,
                    wantFamiliarAnchor = plan.sandwichAnchors && picked.size in sandwichSlots,
                    profile = profile,
                ) ?: continue

                val chosen = poolForShelf.removeAt(chosenIdx).track
                if (seenAcrossShelves.add(trackKey(chosen.artist, chosen.title))) {
                    picked += chosen
                    val ak = normalizeKey(chosen.artist)
                    artistCountsPerShelf[i][ak] = (artistCountsPerShelf[i][ak] ?: 0) + 1
                }
            }
        }

        val minTracksPerShelf = if (uniqueCandidates.size >= 16) 3 else 1
        return plans.mapIndexedNotNull { i, plan ->
            val tracks = picksPerShelf[i]
            if (tracks.size >= minTracksPerShelf) {
                IntegrationShelf(
                    id = plan.id,
                    title = plan.title,
                    subtitle = plan.subtitle,
                    kind = "tracks",
                    tracks = tracks.map(toIntegrationTrack),
                )
            } else {
                null
            }
        }
    }

    private fun titleCase(raw: String): String =
        raw.split(' ').filter { it.isNotBlank() }.joinToString(" ") { w ->
            w.replaceFirstChar { c -> c.uppercase() }
        }

    private data class Quintuple<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)
}
