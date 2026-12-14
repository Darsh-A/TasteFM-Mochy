package com.tastefm

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.min

enum class DiscoveryMode(
    val id: String,
    val label: String,
    val popBegin: Int,
    val popEnd: Int,
) {
    BALANCED("balanced", "Balanced — Comfort + Discovery", popBegin = 18, popEnd = 85),
    FAMILIAR("familiar", "Comfort First — Close to My Taste", popBegin = 45, popEnd = 100),
    ADVENTUROUS("adventurous", "Explore & Deep Cuts — Fresh Finds", popBegin = 5, popEnd = 55),
    DISCOVERY_ONLY("discovery_only", "Pure Discovery — New Artists Only", popBegin = 5, popEnd = 65);

    companion object {
        fun fromId(id: String?): DiscoveryMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: BALANCED
    }
}

enum class VibeFocus(
    val id: String,
    val label: String,
    val tags: List<String>,
) {
    AUTO("auto", "Auto — Match Profile + Time", emptyList()),
    UPBEAT("upbeat", "Upbeat & Feel-Good", listOf("indie pop", "synthpop", "electropop", "funk", "dance")),
    CHILL_WARM("chill_warm", "Warm & Laid-back", listOf("neo-soul", "r&b", "indie folk", "bossa nova", "bedroom pop")),
    DREAMY("dreamy", "Dreamy & Atmospheric", listOf("dream pop", "shoegaze", "synthwave", "art pop", "trip-hop")),
    HIGH_ENERGY("energy", "High Energy & Driving", listOf("indie rock", "alt-pop", "electronic", "post-punk", "hip hop"));

    companion object {
        fun fromId(id: String?): VibeFocus =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class TimeOfDayMode(val id: String, val label: String) {
    HYBRID("hybrid", "Hybrid — Your Clock + Universal Vibe"),
    UNIVERSAL_VIBE("universal_vibe", "Universal Vibe for Time of Day"),
    PERSONAL_CLOCK("personal_clock", "My Listening Clock Only"),
    OFF("off", "Off");

    companion object {
        fun fromId(id: String?): TimeOfDayMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: HYBRID
    }
}

enum class Chronotype(val id: String, val label: String, val fixedShiftHours: Int?) {
    AUTO("auto", "Auto-Detect from History", null),
    STANDARD("standard", "Standard Clock (No Shift)", 0),
    NIGHT_OWL("night_owl", "Night Owl (-2h Shift)", -2),
    EARLY_BIRD("early_bird", "Early Bird (+2h Shift)", 2);

    companion object {
        fun fromId(id: String?): Chronotype =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class EraPreference(val id: String, val label: String) {
    ANY("any", "Any Era"),
    RECENT("recent", "Current & Recent (2018+)"),
    MODERN_2000S("2000s", "2000s – 2010s"),
    CLASSIC("classic", "Classic & Retro (Pre-2000)");

    fun matchesYear(year: Int): Boolean = when (this) {
        ANY -> true
        RECENT -> year >= 2018
        MODERN_2000S -> year in 2000..2017
        CLASSIC -> year in 1920..1999
    }

    companion object {
        fun fromId(id: String?): EraPreference =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: ANY
    }
}

enum class RepetitionDecay(
    val id: String,
    val label: String,
    val recentTrackPenalty: Double,
    val recentArtistPenalty: Double,
) {
    FRESH("fresh", "High Variety — Avoid Recent Repeats", recentTrackPenalty = 6.5, recentArtistPenalty = 1.6),
    MODERATE("moderate", "Balanced Replay — Allow Favorites", recentTrackPenalty = 2.0, recentArtistPenalty = 0.5);

    companion object {
        fun fromId(id: String?): RepetitionDecay =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: FRESH
    }
}

/**
 * 5-block diurnal listening structure informed by large-scale chronobiology & streaming studies
 * (Morning 5-11, Afternoon 12-16, Evening 17-20, Night 21-23, Late Night / Early AM 0-4),
 * with weekday vs. weekend energy/valence differentiation.
 */
enum class DayPeriod(
    val label: String,
    val shelfTitle: String,
    val universalSubtitle: String,
    val hybridSubtitle: String,
    val clockSubtitle: String,
    val weekdayVibeTags: List<String>,
    val weekendVibeTags: List<String>,
) {
    MORNING(
        label = "Morning",
        shelfTitle = "Morning Lift",
        universalSubtitle = "Bright, warm & melodic morning vibes",
        hybridSubtitle = "Your morning habits blended with crisp picks",
        clockSubtitle = "What you usually play in the morning",
        weekdayVibeTags = listOf("indie pop", "acoustic", "soul", "city pop", "folk pop"),
        weekendVibeTags = listOf("bossa nova", "acoustic", "indie folk", "neo-soul", "jazz"),
    ),
    AFTERNOON(
        label = "Afternoon",
        shelfTitle = "Afternoon Momentum",
        universalSubtitle = "Crisp, feel-good grooves for mid-day energy",
        hybridSubtitle = "Mid-day momentum tuned to your taste",
        clockSubtitle = "Picked from your afternoon listening",
        weekdayVibeTags = listOf("alt-pop", "indie rock", "funk", "electropop", "nu-disco"),
        weekendVibeTags = listOf("indie pop", "funk", "synthpop", "pop", "house"),
    ),
    EVENING(
        label = "Evening",
        shelfTitle = "Evening Drift",
        universalSubtitle = "Rich, warm grooves as the day winds down",
        hybridSubtitle = "Golden-hour warmth & your evening rotation",
        clockSubtitle = "Sounds for your evening",
        weekdayVibeTags = listOf("r&b", "neo-soul", "synthpop", "alternative", "chillwave"),
        weekendVibeTags = listOf("nu-disco", "dance", "r&b", "synthpop", "indie pop"),
    ),
    NIGHT(
        label = "Night",
        shelfTitle = "Night Unwind",
        universalSubtitle = "Warm, atmospheric tracks for tonight",
        hybridSubtitle = "Evening-to-night flow shaped by your taste",
        clockSubtitle = "What you gravitate toward at night",
        weekdayVibeTags = listOf("dream pop", "art pop", "indie r&b", "synthwave", "trip-hop"),
        weekendVibeTags = listOf("synthwave", "dream pop", "indie r&b", "electropop", "alternative"),
    ),
    LATE_NIGHT(
        label = "Late Night",
        shelfTitle = "After Hours",
        universalSubtitle = "Atmospheric, moody & lush late-night vibes",
        hybridSubtitle = "Late-night atmosphere shaped by your taste",
        clockSubtitle = "What you gravitate toward late at night",
        weekdayVibeTags = listOf("dream pop", "shoegaze", "trip-hop", "dark pop", "post-punk"),
        weekendVibeTags = listOf("dream pop", "trip-hop", "synthwave", "shoegaze", "jazz"),
    );

    fun vibeTagsFor(isWeekend: Boolean): List<String> =
        if (isWeekend) weekendVibeTags else weekdayVibeTags

    companion object {
        fun fromHour(hour: Int): DayPeriod = when (hour) {
            in 5..11 -> MORNING
            in 12..16 -> AFTERNOON
            in 17..20 -> EVENING
            in 21..23 -> NIGHT
            else -> LATE_NIGHT
        }
    }
}

data class AlgorithmConfig(
    val discoveryMode: DiscoveryMode = DiscoveryMode.BALANCED,
    val vibeFocus: VibeFocus = VibeFocus.AUTO,
    val todMode: TimeOfDayMode = TimeOfDayMode.HYBRID,
    val chronotype: Chronotype = Chronotype.AUTO,
    val eraPreference: EraPreference = EraPreference.ANY,
    val repDecay: RepetitionDecay = RepetitionDecay.FRESH,
    val adaptiveExploration: Boolean = true,
    val sandwichFamiliarity: Boolean = true,
    val boostVibesRaw: String = "",
) {
    val boostedWords: List<String> = boostVibesRaw
        .split(',', ';', '\n')
        .map { it.trim().lowercase() }
        .filter { it.length >= 2 }
        .distinct()
}

enum class CandidateSource(val baseWeight: Double) {
    CF_RECOMMENDATION(2.6),
    SIMILAR_TRACK(2.4),
    SIMILAR_ARTIST(2.1),
    BOOSTED_TAG(2.4),
    VIBE_LENS(1.9),
    TOD_VIBE(2.0),
    USER_CLOCK(1.7),
    USER_TOP(1.3),
    CHART_FALLBACK(0.7),
}

data class TasteProfile(
    val artistFamiliarity: Map<String, Double>,
    val recentTrackKeys: Set<String>,
    val veryRecentTrackKeys: Set<String>,
    val recentArtistCounts: Map<String, Int>,
    val topTasteTags: Map<String, Double>,
    val clockArtistsForPeriod: Set<String>,
    val lovedTrackKeys: Set<String> = emptySet(),
    val lovedArtists: Set<String> = emptySet(),
    val lovedTags: Set<String> = emptySet(),
    val dislikedTrackKeys: Set<String> = emptySet(),
    val dislikedArtists: Set<String> = emptySet(),
    val dislikedTags: Set<String> = emptySet(),
    val sessionArtists: Set<String> = emptySet(),
    val sessionTags: Set<String> = emptySet(),
) {
    companion object {
        fun build(
            recentTracks: List<TasteTrack>,
            topArtists: List<TasteArtist>,
            artistTagsMap: Map<String, List<TasteTag>>,
            currentPeriod: DayPeriod,
            zoneId: ZoneId,
            gateFilter: MusicGateFilter,
            lovedTracks: List<TasteTrack> = emptyList(),
            dislikedTracks: List<TasteTrack> = emptyList(),
            effectiveClockHourOffset: Int = 0,
        ): TasteProfile {
            val artistFamiliarity = HashMap<String, Double>()
            val topSize = topArtists.size.coerceAtLeast(1)
            topArtists.forEachIndexed { idx, artist ->
                val key = normalizeKey(artist.name)
                if (key.isNotEmpty()) {
                    val rankWeight = 1.0 - (idx.toDouble() / (topSize + 1)) * 0.7
                    artistFamiliarity[key] = maxOf(artistFamiliarity[key] ?: 0.0, rankWeight)
                }
            }

            val recentArtistCounts = HashMap<String, Int>()
            recentTracks.take(25).forEachIndexed { idx, t ->
                val key = normalizeKey(t.artist)
                if (key.isNotEmpty()) {
                    recentArtistCounts[key] = (recentArtistCounts[key] ?: 0) + 1
                    val recWeight = ((25 - idx) / 25.0) * 0.55
                    artistFamiliarity[key] = maxOf(artistFamiliarity[key] ?: 0.0, recWeight)
                }
            }

            val lovedArtists = lovedTracks.map { normalizeKey(it.artist) }.filter { it.isNotEmpty() }.toSet()
            lovedArtists.forEach { ak ->
                artistFamiliarity[ak] = maxOf(artistFamiliarity[ak] ?: 0.0, 0.75)
            }
            val lovedTrackKeys = lovedTracks.map { trackKey(it.artist, it.title) }.toSet()
            val lovedTags = buildSet {
                lovedTracks.forEach { t ->
                    t.tags.forEach { tag -> addCleanTag(tag.name, gateFilter, this) }
                    artistTagsMap[normalizeKey(t.artist)]?.forEach { tag -> addCleanTag(tag.name, gateFilter, this) }
                }
            }

            val dislikedTrackKeys = dislikedTracks.map { trackKey(it.artist, it.title) }.toSet()
            val dislikedArtists = dislikedTracks.map { normalizeKey(it.artist) }
                .filter { it.isNotEmpty() && it !in lovedArtists }
                .toSet()
            val dislikedTags = buildSet {
                dislikedTracks.forEach { t ->
                    t.tags.forEach { tag -> addCleanTag(tag.name, gateFilter, this) }
                }
                removeAll(lovedTags)
            }

            val recentTrackKeys = recentTracks.take(30)
                .map { trackKey(it.artist, it.title) }
                .toSet()
            val veryRecentTrackKeys = recentTracks.take(8)
                .map { trackKey(it.artist, it.title) }
                .toSet()

            val tagWeights = HashMap<String, Double>()
            topArtists.forEachIndexed { idx, artist ->
                val artistWeight = 1.0 / (1.0 + idx * 0.35)
                val tags = artistTagsMap[normalizeKey(artist.name)].orEmpty()
                tags.asSequence()
                    .map { it.name.trim().lowercase() }
                    .filter { isUsefulTasteTag(it, gateFilter) }
                    .take(4)
                    .forEach { tag ->
                        tagWeights[tag] = (tagWeights[tag] ?: 0.0) + artistWeight
                    }
            }
            lovedTags.forEach { tag ->
                tagWeights[tag] = (tagWeights[tag] ?: 0.0) + 0.9
            }

            // Last 5 scrobbles capture active listening session mood for Queue / Up Next
            val sessionTracks = recentTracks.take(5)
            val sessionArtists = sessionTracks.map { normalizeKey(it.artist) }.filter { it.isNotEmpty() }.toSet()
            val sessionTags = buildSet {
                sessionTracks.forEach { t ->
                    t.tags.forEach { tag -> addCleanTag(tag.name, gateFilter, this) }
                    artistTagsMap[normalizeKey(t.artist)]?.take(3)?.forEach { tag -> addCleanTag(tag.name, gateFilter, this) }
                }
            }

            val clockArtists = recentTracks.asSequence()
                .filter { track ->
                    val ts = track.playedAtMs ?: return@filter false
                    val rawHour = Instant.ofEpochMilli(ts).atZone(zoneId).hour
                    val shiftedHour = ((rawHour + effectiveClockHourOffset) % 24 + 24) % 24
                    DayPeriod.fromHour(shiftedHour) == currentPeriod
                }
                .map { normalizeKey(it.artist) }
                .filter { it.isNotEmpty() }
                .toSet()

            return TasteProfile(
                artistFamiliarity = artistFamiliarity,
                recentTrackKeys = recentTrackKeys,
                veryRecentTrackKeys = veryRecentTrackKeys,
                recentArtistCounts = recentArtistCounts,
                topTasteTags = tagWeights,
                clockArtistsForPeriod = clockArtists,
                lovedTrackKeys = lovedTrackKeys,
                lovedArtists = lovedArtists,
                lovedTags = lovedTags,
                dislikedTrackKeys = dislikedTrackKeys,
                dislikedArtists = dislikedArtists,
                dislikedTags = dislikedTags,
                sessionArtists = sessionArtists,
                sessionTags = sessionTags,
            )
        }

        private fun addCleanTag(raw: String, gateFilter: MusicGateFilter, dest: MutableSet<String>) {
            val norm = raw.trim().lowercase()
            if (isUsefulTasteTag(norm, gateFilter)) dest += norm
        }

        private fun isUsefulTasteTag(tag: String, gateFilter: MusicGateFilter): Boolean =
            tag.length in 2..24 &&
                tag !in IgnoredMetaTags &&
                !gateFilter.isGatedByTags(listOf(TasteTag(tag, 100)))

        private val IgnoredMetaTags = setOf(
            "seen live", "favorites", "favourite", "favourites", "albums i own",
            "under 2000 listeners", "my library", "all", "music", "spotify",
            "awesome", "love", "check out", "loved", "electronic dance music",
        )
    }
}

data class CandidateTrack(
    val track: TasteTrack,
    val source: CandidateSource,
    val score: Double = 0.0,
)

/**
 * Multi-factor ranking & sequencing engine featuring:
 * - Instagram-style keyword/tag boosting & loved/disliked feedback loops
 * - Configurable exploration vs. familiarity with Spotify-style Sandwich anchoring
 * - 5-block circadian & weekday/weekend vibes with Night Owl / Early Bird chronotypes
 * - Context-adaptive novelty, era lens, session continuity, smooth tag transitions, and refresh jitter
 */
object TasteAlgorithm {

    fun detectChronotypeShiftHours(
        chronotype: Chronotype,
        recentTracks: List<TasteTrack>,
        zoneId: ZoneId,
    ): Int {
        chronotype.fixedShiftHours?.let { return it }
        val hours = recentTracks.mapNotNull { t ->
            t.playedAtMs?.let { Instant.ofEpochMilli(it).atZone(zoneId).hour }
        }
        if (hours.size < 6) return 0
        val lateCount = hours.count { it >= 22 || it <= 4 }.toDouble() / hours.size
        val earlyCount = hours.count { it in 5..9 }.toDouble() / hours.size
        return when {
            lateCount >= 0.40 -> -2
            earlyCount >= 0.35 && lateCount < 0.12 -> 2
            else -> 0
        }
    }

    fun effectiveHour(rawHour: Int, shiftHours: Int): Int =
        ((rawHour + shiftHours) % 24 + 24) % 24

    fun cleanBoostedWords(config: AlgorithmConfig, gateFilter: MusicGateFilter): List<String> =
        config.boostedWords.filterNot { word ->
            gateFilter.isGatedByMetadata(word, word, null) ||
                gateFilter.isGatedByTags(listOf(TasteTag(word, 100)))
        }

    fun activeTodVibeTags(
        period: DayPeriod,
        isWeekend: Boolean,
        config: AlgorithmConfig,
        gateFilter: MusicGateFilter,
    ): List<String> {
        val raw = (config.vibeFocus.tags + period.vibeTagsFor(isWeekend)).distinct()
        return raw.filterNot { tag ->
            gateFilter.isGatedByMetadata(tag, tag, null) ||
                gateFilter.isGatedByTags(listOf(TasteTag(tag, 100)))
        }.take(4)
    }

    fun scoreCandidate(
        track: TasteTrack,
        source: CandidateSource,
        profile: TasteProfile,
        config: AlgorithmConfig,
        activeBoostWords: List<String>,
        activeVibeTags: Set<String>,
        period: DayPeriod = DayPeriod.AFTERNOON,
        isWeekend: Boolean = false,
        applySessionWeight: Boolean = false,
        jitterSeed: Long = 0L,
        artistTagsLookup: (String) -> List<String> = { emptyList() },
    ): Double {
        val artistK = normalizeKey(track.artist)
        val trkK = trackKey(track.artist, track.title)
        val familiarity = profile.artistFamiliarity[artistK] ?: 0.0

        val trackTags = buildSet {
            track.tags.forEach { t ->
                val norm = t.name.trim().lowercase()
                if (norm.isNotEmpty()) add(norm)
            }
            artistTagsLookup(artistK).forEach { add(it) }
        }
        val textBlob = "${track.title} ${track.artist} ${track.album.orEmpty()}".lowercase()

        // 1. Instagram-style Boosted Words ("more of these")
        var boostScore = 0.0
        for (word in activeBoostWords) {
            when {
                word in trackTags || trackTags.any { it.contains(word) || word.contains(it) } -> boostScore += 3.2
                textBlob.contains(word) -> boostScore += 2.2
            }
        }
        boostScore = min(boostScore, 8.0)

        // 2. Explicit Loved / Disliked feedback + Taste DNA
        var tasteScore = 0.0
        for (tag in trackTags) {
            profile.topTasteTags[tag]?.let { weight -> tasteScore += min(weight, 1.5) }
        }
        tasteScore = min(tasteScore, 3.6)

        val lovedBoost = when {
            trkK in profile.lovedTrackKeys -> 1.8
            artistK in profile.lovedArtists -> 1.5
            trackTags.any { it in profile.lovedTags } -> 0.9
            else -> 0.0
        }
        val dislikePenalty = when {
            artistK in profile.dislikedArtists -> 3.8
            trackTags.any { it in profile.dislikedTags } -> 1.3
            else -> 0.0
        }

        // 3. Mood / Time-of-Day Vibe alignment
        var vibeHits = 0
        for (tag in activeVibeTags) {
            if (tag in trackTags || trackTags.any { it.contains(tag) }) vibeHits++
        }
        val clockBonus = if (artistK in profile.clockArtistsForPeriod) 0.9 else 0.0
        val vibeScore = min(vibeHits * 1.4, 3.2) + clockBonus

        // 4. Context-Adaptive Exploration / Novelty curve
        val adaptiveNoveltyMult = if (config.adaptiveExploration && config.discoveryMode != DiscoveryMode.DISCOVERY_ONLY) {
            when {
                period == DayPeriod.AFTERNOON || isWeekend -> 1.25
                period == DayPeriod.NIGHT || period == DayPeriod.LATE_NIGHT -> 0.80
                else -> 1.0
            }
        } else {
            1.0
        }
        val adaptiveComfortMult = if (config.adaptiveExploration && (period == DayPeriod.NIGHT || period == DayPeriod.LATE_NIGHT)) {
            1.28
        } else {
            1.0
        }

        val pop = track.popularityPercent
        val noveltyScore = when (config.discoveryMode) {
            DiscoveryMode.FAMILIAR -> {
                val popBonus = if (pop != null) (pop / 100.0) * 1.4 else 0.5
                (familiarity * 2.4 * adaptiveComfortMult) + popBonus
            }
            DiscoveryMode.BALANCED -> {
                val freshBonus = (1.0 - familiarity) * 1.8 * adaptiveNoveltyMult
                val anchorBonus = if (familiarity in 0.1..0.75) 0.8 * adaptiveComfortMult else 0.0
                freshBonus + anchorBonus
            }
            DiscoveryMode.ADVENTUROUS -> {
                val freshBonus = (1.0 - familiarity) * 4.2 * adaptiveNoveltyMult
                val gemBonus = if (pop != null && pop in 4.0..55.0) 1.5 else 0.0
                val knownPenalty = if (familiarity >= 0.45) -2.4 else 0.0
                freshBonus + gemBonus + knownPenalty
            }
            DiscoveryMode.DISCOVERY_ONLY -> {
                if (familiarity == 0.0) {
                    val gemBonus = if (pop != null && pop in 5.0..70.0) 1.4 else 0.4
                    5.5 + gemBonus
                } else {
                    -7.5 * familiarity
                }
            }
        }

        // 5. Era Preference
        val eraScore = track.releaseYear?.let { y ->
            if (config.eraPreference == EraPreference.ANY) 0.0
            else if (config.eraPreference.matchesYear(y)) 3.0 else -2.2
        } ?: 0.0

        // 6. Active Session Continuity (strongest for Up Next queue)
        val sessionBonus = if (applySessionWeight) {
            when {
                artistK in profile.sessionArtists && trkK !in profile.veryRecentTrackKeys -> 1.6
                trackTags.any { it in profile.sessionTags } -> 1.1
                else -> 0.0
            }
        } else {
            0.0
        }

        // 7. Repetition Decay
        val recentPenalty = if (trkK in profile.recentTrackKeys) config.repDecay.recentTrackPenalty else 0.0
        val artistRecents = (profile.recentArtistCounts[artistK] ?: 0).coerceAtMost(4)
        val artistRepPenalty = artistRecents * config.repDecay.recentArtistPenalty * 0.45

        // 8. Soft Epsilon-Greedy Jitter for Home Pull-to-Refresh Variety
        val jitter = if (jitterSeed != 0L) {
            val h = trkK.hashCode().toLong() * 6364136223846793005L xor jitterSeed
            val unit = ((h ushr 16) and 0xFFFFL).toDouble() / 65535.0 * 2.0 - 1.0
            val amp = if (config.discoveryMode == DiscoveryMode.ADVENTUROUS || config.discoveryMode == DiscoveryMode.DISCOVERY_ONLY) 0.75 else 0.45
            unit * amp
        } else {
            0.0
        }

        return source.baseWeight +
            boostScore +
            tasteScore +
            lovedBoost +
            vibeScore +
            noveltyScore +
            eraScore +
            sessionBonus +
            jitter -
            dislikePenalty -
            recentPenalty -
            artistRepPenalty
    }

    /**
     * Picks up to [max] tracks using:
     * - Optional Spotify-style Sandwich Strategy (placing trusted familiar anchors inside discovery sequences)
     * - Smooth tag/era transition affinity between consecutive tracks
     * - Adjacent artist de-duplication and cross-shelf uniqueness
     */
    fun selectDiverse(
        scored: List<CandidateTrack>,
        seenTrackKeys: MutableSet<String>,
        max: Int = 7,
        maxPerArtist: Int = 1,
        excludeKnownArtists: Boolean = false,
        profile: TasteProfile? = null,
        sandwichFamiliarity: Boolean = false,
        discoveryMode: DiscoveryMode = DiscoveryMode.BALANCED,
        smoothFlow: Boolean = false,
    ): List<TasteTrack> {
        val sorted = scored.sortedByDescending { it.score }
        val pool = if (excludeKnownArtists && profile != null) {
            sorted.filter { (profile.artistFamiliarity[normalizeKey(it.track.artist)] ?: 0.0) < 0.15 }
                .ifEmpty { sorted }
        } else {
            sorted
        }

        val anchorSlots = if (
            sandwichFamiliarity &&
            !excludeKnownArtists &&
            discoveryMode != DiscoveryMode.DISCOVERY_ONLY &&
            discoveryMode != DiscoveryMode.FAMILIAR &&
            profile != null &&
            max >= 4
        ) {
            setOf(1, 5)
        } else {
            emptySet()
        }

        val picked = mutableListOf<TasteTrack>()
        val artistCounts = HashMap<String, Int>()
        val remaining = pool.filterTo(mutableListOf()) { cand ->
            trackKey(cand.track.artist, cand.track.title) !in seenTrackKeys
        }

        while (picked.size < max && remaining.isNotEmpty()) {
            val slotIdx = picked.size
            val prevTrack = picked.lastOrNull()
            val prevArtist = prevTrack?.let { normalizeKey(it.artist) }
            val prevTags = prevTrack?.tags?.map { normalizeKey(it.name) }?.toSet().orEmpty()
            val prevYear = prevTrack?.releaseYear
            val wantAnchor = slotIdx in anchorSlots

            val bestIdx = chooseNextCandidateIndex(
                remaining = remaining,
                artistCounts = artistCounts,
                maxPerArtist = maxPerArtist,
                prevArtist = prevArtist,
                prevTags = prevTags,
                prevYear = prevYear,
                smoothFlow = smoothFlow,
                wantFamiliarAnchor = wantAnchor,
                profile = profile,
            ) ?: break

            val chosen = remaining.removeAt(bestIdx).track
            val tk = trackKey(chosen.artist, chosen.title)
            if (seenTrackKeys.add(tk)) {
                picked += chosen
                val ak = normalizeKey(chosen.artist)
                artistCounts[ak] = (artistCounts[ak] ?: 0) + 1
            }
        }

        return picked
    }

    internal fun chooseNextCandidateIndex(
        remaining: List<CandidateTrack>,
        artistCounts: Map<String, Int>,
        maxPerArtist: Int,
        prevArtist: String?,
        prevTags: Set<String>,
        prevYear: Int?,
        smoothFlow: Boolean,
        wantFamiliarAnchor: Boolean,
        profile: TasteProfile?,
    ): Int? {
        var bestIdx: Int? = null
        var bestEffective = Double.NEGATIVE_INFINITY
        var sameArtistFallbackIdx: Int? = null
        var sameArtistFallbackScore = Double.NEGATIVE_INFINITY

        for (i in remaining.indices) {
            val cand = remaining[i]
            val ak = normalizeKey(cand.track.artist)
            val tk = trackKey(cand.track.artist, cand.track.title)
            if ((artistCounts[ak] ?: 0) >= maxPerArtist) continue

            var eff = cand.score
            if (wantFamiliarAnchor && profile != null) {
                val fam = profile.artistFamiliarity[ak] ?: 0.0
                val isNonVeryRecent = tk !in profile.veryRecentTrackKeys
                if (fam >= 0.25 && isNonVeryRecent) {
                    eff += 2.6 + fam
                }
            }
            if (smoothFlow && (prevTags.isNotEmpty() || prevYear != null)) {
                val candTags = cand.track.tags.map { normalizeKey(it.name) }
                if (prevTags.isNotEmpty() && candTags.any { it in prevTags }) {
                    eff += 0.75
                }
                if (prevYear != null && cand.track.releaseYear != null && abs(prevYear - cand.track.releaseYear) <= 8) {
                    eff += 0.35
                }
            }

            if (prevArtist != null && prevArtist == ak) {
                if (eff > sameArtistFallbackScore) {
                    sameArtistFallbackScore = eff
                    sameArtistFallbackIdx = i
                }
                continue
            }
            if (eff > bestEffective) {
                bestEffective = eff
                bestIdx = i
            }
        }
        return bestIdx ?: sameArtistFallbackIdx
    }
}

internal fun normalizeKey(raw: String): String = raw.trim().lowercase()
internal fun trackKey(artist: String, title: String): String =
    "${normalizeKey(artist)}|${normalizeKey(title)}"
