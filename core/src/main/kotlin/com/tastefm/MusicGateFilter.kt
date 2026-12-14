package com.tastefm

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Filters out gated music categories (by default: lo-fi, sleep, ambient noise, meditation, study beats)
 * and user-blocked words/tags from both recommendation seeds and recommendation/home outputs.
 */
class MusicGateFilter(
    val enabled: Boolean = true,
    val gateTopStatsAndShelves: Boolean = true,
    customTagsRaw: String = "",
    mutedArtistsRaw: String = "",
) {
    val customTags: Set<String> = parseCommaSet(customTagsRaw)
    val mutedArtists: Set<String> = parseCommaSet(mutedArtistsRaw)

    private val effectiveTags: Set<String> = DefaultGatedTags + customTags

    private fun parseCommaSet(raw: String): Set<String> = raw
        .split(',', ';', '\n')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

    fun isMutedArtist(artist: String): Boolean {
        if (mutedArtists.isEmpty()) return false
        val normalized = artist.trim().lowercase()
        if (normalized.isEmpty()) return false
        return normalized in mutedArtists || mutedArtists.any { containsPhrase(normalized, it) }
    }

    fun isGatedByMetadata(title: String, artist: String, album: String? = null): Boolean {
        if (isMutedArtist(artist)) return true
        if (!enabled && customTags.isEmpty()) return false
        val fields = listOfNotNull(title, artist, album)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        for (text in fields) {
            if (enabled && DefaultMetadataPhrases.any { phrase -> containsPhrase(text, phrase) }) {
                return true
            }
            if (customTags.any { tag -> containsPhrase(text, tag) }) {
                return true
            }
        }
        return false
    }

    fun isGatedByTags(tags: List<TasteTag>): Boolean {
        if ((!enabled && customTags.isEmpty()) || tags.isEmpty()) return false
        val active = if (enabled) effectiveTags else customTags
        tags.forEachIndexed { index, tag ->
            val normalized = tag.name.trim().lowercase()
            if (normalized in active) {
                if (tag.count >= MIN_TAG_WEIGHT || (tag.count == 0 && index < 3)) {
                    return true
                }
            }
        }
        return false
    }

    suspend fun filterTracks(
        tracks: List<TasteTrack>,
        provider: TasteProvider,
        maxResults: Int = tracks.size,
    ): List<TasteTrack> {
        val noTagRules = !enabled && customTags.isEmpty()
        if (noTagRules && mutedArtists.isEmpty()) return tracks.take(maxResults)
        if (tracks.isEmpty()) return emptyList()

        // 1. Instant zero-network filter on muted artists, metadata phrases, and inline tags
        val metaClean = tracks.filterNot { track ->
            isGatedByMetadata(track.title, track.artist, track.album) ||
                (!noTagRules && track.tags.isNotEmpty() && isGatedByTags(track.tags))
        }
        if (metaClean.isEmpty() || noTagRules) return metaClean.take(maxResults)

        // 2. Batch enrich remaining tracks (on ListenBrainz resolves up to 50 MBIDs in 1-2 GET calls
        //    and warms artistTagCache & trackTagCache at the same time)
        val enriched = withTimeoutOrNull(ENRICH_BUDGET_MS) {
            provider.batchEnrichTracks(metaClean)
        } ?: metaClean

        val afterEnrich = enriched.filterNot { it.tags.isNotEmpty() && isGatedByTags(it.tags) }
        if (afterEnrich.isEmpty()) return emptyList()

        // 3. Batch-fetch artist tags (1 HTTP call on ListenBrainz) + bounded fallback
        val distinctArtists = afterEnrich
            .distinctBy { it.artist.trim().lowercase() }
            .map { TasteArtist(name = it.artist, mbid = it.artistMbid) }

        val artistGatedMap = HashMap<String, Boolean>()
        val batchedTags = withTimeoutOrNull(ENRICH_BUDGET_MS) {
            provider.getArtistTagsBatch(distinctArtists)
        }.orEmpty()
        batchedTags.forEach { (key, tags) -> artistGatedMap[key] = isGatedByTags(tags) }

        val maxUnbatchedChecks = if (provider.service == TasteService.LISTENBRAINZ) 2 else MAX_ARTIST_TAG_CHECKS
        val unbatchedArtists = distinctArtists
            .filter { it.name.trim().lowercase() !in artistGatedMap }
            .take(maxUnbatchedChecks)

        if (unbatchedArtists.isNotEmpty()) {
            val gate = Semaphore(3)
            withTimeoutOrNull(ARTIST_GATE_BUDGET_MS) {
                coroutineScope {
                    unbatchedArtists.map { artist ->
                        async {
                            val tags = gate.withPermit { provider.getArtistTags(artist.name, artist.mbid) }
                            artist.name.trim().lowercase() to isGatedByTags(tags)
                        }
                    }.awaitAll()
                }
            }?.forEach { (key, gated) -> artistGatedMap[key] = gated }
        }

        // 4. Keep non-gated tracks; only run unbatched track tag lookups on fast Audioscrobbler APIs
        val trackGate = Semaphore(3)
        val checkIndividualTrackTags = provider.service != TasteService.LISTENBRAINZ
        val finalTracks = coroutineScope {
            afterEnrich.map { track ->
                async {
                    if (artistGatedMap[track.artist.trim().lowercase()] == true) {
                        return@async null
                    }
                    if (track.tags.isNotEmpty() || !checkIndividualTrackTags) {
                        return@async track
                    }
                    val trackTags = withTimeoutOrNull(TRACK_TAG_TIMEOUT_MS) {
                        trackGate.withPermit { provider.getTrackTags(track.artist, track.title, track.recordingMbid) }
                    }.orEmpty()
                    if (isGatedByTags(trackTags)) null else track
                }
            }.awaitAll()
        }

        return finalTracks.filterNotNull().take(maxResults)
    }

    suspend fun filterArtists(
        artists: List<TasteArtist>,
        provider: TasteProvider,
        maxResults: Int = artists.size,
    ): List<TasteArtist> {
        val noTagRules = !enabled && customTags.isEmpty()
        if ((noTagRules && mutedArtists.isEmpty()) || artists.isEmpty()) return artists.take(maxResults)

        val preFiltered = artists.filterNot { isGatedByMetadata(title = "", artist = it.name) }
        if (preFiltered.isEmpty() || noTagRules) return preFiltered.take(maxResults)

        val batched = withTimeoutOrNull(ENRICH_BUDGET_MS) {
            provider.getArtistTagsBatch(preFiltered)
        }.orEmpty()
        val unbatched = preFiltered.filter { it.name.trim().lowercase() !in batched }
        val maxFallback = if (provider.service == TasteService.LISTENBRAINZ) 3 else preFiltered.size

        val fallbackTags = HashMap<String, List<TasteTag>>()
        if (unbatched.isNotEmpty() && maxFallback > 0) {
            val gate = Semaphore(3)
            withTimeoutOrNull(ARTIST_GATE_BUDGET_MS) {
                coroutineScope {
                    unbatched.take(maxFallback).map { artist ->
                        async {
                            artist.name.trim().lowercase() to gate.withPermit { provider.getArtistTags(artist.name, artist.mbid) }
                        }
                    }.awaitAll()
                }
            }?.forEach { (key, tags) -> fallbackTags[key] = tags }
        }

        return preFiltered.filterNot { artist ->
            val key = artist.name.trim().lowercase()
            val tags = batched[key] ?: fallbackTags[key].orEmpty()
            isGatedByTags(tags)
        }.take(maxResults)
    }

    private fun containsPhrase(haystack: String, needle: String): Boolean {
        if (needle.isEmpty()) return false
        val escaped = Regex.escape(needle)
        val regex = Regex("(?<![a-z0-9])$escaped(?![a-z0-9])")
        return regex.containsMatchIn(haystack)
    }

    companion object {
        const val MIN_TAG_WEIGHT = 20
        private const val MAX_ARTIST_TAG_CHECKS = 10
        private const val ENRICH_BUDGET_MS = 3_000L
        private const val ARTIST_GATE_BUDGET_MS = 3_500L
        private const val TRACK_TAG_TIMEOUT_MS = 2_000L

        val DefaultGatedTags = setOf(
            "lofi", "lo-fi", "lo fi", "chillhop", "lofi hip hop", "lofi hip-hop",
            "lofi beats", "chill beats", "study", "study music", "study beats",
            "jazzhop", "beats to study", "beats to relax",
            "sleep", "sleeping", "sleep music", "deep sleep", "sleep sounds",
            "ambient sleep", "white noise", "brown noise", "pink noise",
            "rain", "rain sounds", "nature sounds", "thunderstorm", "ocean waves",
            "asmr", "meditation", "guided meditation", "relaxation", "lullaby",
            "lullabies", "binaural", "binaural beats", "solfeggio", "healing",
            "spa", "zen", "insomnia",
        )

        val DefaultMetadataPhrases = setOf(
            "lofi", "lo-fi", "lo fi", "chillhop", "lofi girl", "chilledcow",
            "study beats", "beats to study", "beats to relax", "chill beats",
            "sleep music", "sleep sounds", "deep sleep", "white noise",
            "brown noise", "pink noise", "rain sounds", "ocean waves",
            "nature sounds", "binaural beats", "guided meditation",
            "delta waves", "theta waves", "asmr", "432hz", "528hz",
        )
    }
}
