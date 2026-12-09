package com.tastefm

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Filters out gated music categories (by default: lo-fi, sleep, ambient noise, meditation, study beats)
 * from both recommendation seeds and recommendation/home outputs so they are not suggested on Home or Queue.
 */
class MusicGateFilter(
    val enabled: Boolean = true,
    val gateTopStatsAndShelves: Boolean = true,
    customTagsRaw: String = "",
) {
    val customTags: Set<String> = customTagsRaw
        .split(',', ';', '\n')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

    private val effectiveTags: Set<String> = DefaultGatedTags + customTags

    fun isGatedByMetadata(title: String, artist: String, album: String? = null): Boolean {
        if (!enabled) return false
        val fields = listOfNotNull(title, artist, album)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        for (text in fields) {
            if (DefaultMetadataPhrases.any { phrase -> containsPhrase(text, phrase) }) {
                return true
            }
            if (customTags.any { tag -> containsPhrase(text, tag) }) {
                return true
            }
        }
        return false
    }

    fun isGatedByTags(tags: List<TasteTag>): Boolean {
        if (!enabled || tags.isEmpty()) return false
        tags.forEachIndexed { index, tag ->
            val normalized = tag.name.trim().lowercase()
            if (normalized in effectiveTags) {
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
        if (!enabled || tracks.isEmpty()) return tracks.take(maxResults)

        val preFiltered = tracks.filterNot { isGatedByMetadata(it.title, it.artist, it.album) }
        if (preFiltered.isEmpty()) return emptyList()

        val gate = Semaphore(3)
        val checked = coroutineScope {
            preFiltered.map { track ->
                async {
                    if (track.tags.isNotEmpty() && isGatedByTags(track.tags)) {
                        null
                    } else {
                        val gated = gate.withPermit {
                            // Check artist tags first (heavily cached per artist, saves ~60% of API calls)
                            val artistGated = isGatedByTags(provider.getArtistTags(track.artist, track.artistMbid))
                            if (artistGated) {
                                true
                            } else if (track.tags.isNotEmpty()) {
                                false
                            } else {
                                isGatedByTags(provider.getTrackTags(track.artist, track.title, track.recordingMbid))
                            }
                        }
                        if (gated) null else track
                    }
                }
            }.awaitAll()
        }
        return checked.filterNotNull().take(maxResults)
    }

    suspend fun filterArtists(
        artists: List<TasteArtist>,
        provider: TasteProvider,
        maxResults: Int = artists.size,
    ): List<TasteArtist> {
        if (!enabled || artists.isEmpty()) return artists.take(maxResults)

        val preFiltered = artists.filterNot { isGatedByMetadata(title = "", artist = it.name) }
        if (preFiltered.isEmpty()) return emptyList()

        val gate = Semaphore(4)
        val checked = coroutineScope {
            preFiltered.map { artist ->
                async {
                    val tags = gate.withPermit { provider.getArtistTags(artist.name, artist.mbid) }
                    if (isGatedByTags(tags)) null else artist
                }
            }.awaitAll()
        }
        return checked.filterNotNull().take(maxResults)
    }

    private fun containsPhrase(haystack: String, needle: String): Boolean {
        if (needle.isEmpty()) return false
        val escaped = Regex.escape(needle)
        val regex = Regex("(?<![a-z0-9])$escaped(?![a-z0-9])")
        return regex.containsMatchIn(haystack)
    }

    companion object {
        const val MIN_TAG_WEIGHT = 20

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
