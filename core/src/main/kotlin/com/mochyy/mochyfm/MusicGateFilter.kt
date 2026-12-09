package com.mochyy.mochyfm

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

    /**
     * Fast, zero-network heuristic check against track title, artist, and album.
     * Uses high-confidence phrases and word-boundary matching to avoid false positives
     * on normal songs that happen to contain words like "sleep" or "rain".
     */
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

    /**
     * Checks Last.fm community tags for a track or artist.
     * Requires meaningful tag weight (>= MIN_TAG_WEIGHT) when counts are provided,
     * or presence in the top 3 tags when Last.fm omits tag counts.
     */
    fun isGatedByTags(tags: List<LastFmTag>): Boolean {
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

    /**
     * Filters a list of tracks using both metadata heuristics and Last.fm community tags
     * (track.getTopTags with artist.getTopTags fallback).
     */
    suspend fun filterTracks(
        tracks: List<LastFmTrack>,
        client: LastFmClient,
        maxResults: Int = tracks.size,
    ): List<LastFmTrack> {
        if (!enabled || tracks.isEmpty()) return tracks.take(maxResults)

        val preFiltered = tracks.filterNot { isGatedByMetadata(it.title, it.artist, it.album) }
        if (preFiltered.isEmpty()) return emptyList()

        val gate = Semaphore(4)
        val checked = coroutineScope {
            preFiltered.map { track ->
                async {
                    val gated = gate.withPermit {
                        val trackTags = client.getTrackTopTags(track.artist, track.title)
                        if (trackTags.isNotEmpty()) {
                            isGatedByTags(trackTags)
                        } else {
                            val artistTags = client.getArtistTopTags(track.artist)
                            isGatedByTags(artistTags)
                        }
                    }
                    if (gated) null else track
                }
            }.awaitAll()
        }
        return checked.filterNotNull().take(maxResults)
    }

    /**
     * Filters a list of artists (e.g. recommendation seeds or top artists) using metadata
     * heuristics and artist.getTopTags.
     */
    suspend fun filterArtists(
        artists: List<LastFmArtist>,
        client: LastFmClient,
        maxResults: Int = artists.size,
    ): List<LastFmArtist> {
        if (!enabled || artists.isEmpty()) return artists.take(maxResults)

        val preFiltered = artists.filterNot { isGatedByMetadata(title = "", artist = it.name) }
        if (preFiltered.isEmpty()) return emptyList()

        val gate = Semaphore(4)
        val checked = coroutineScope {
            preFiltered.map { artist ->
                async {
                    val tags = gate.withPermit { client.getArtistTopTags(artist.name) }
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
            // Lo-fi & study beats
            "lofi",
            "lo-fi",
            "lo fi",
            "chillhop",
            "lofi hip hop",
            "lofi hip-hop",
            "lofi beats",
            "chill beats",
            "study",
            "study music",
            "study beats",
            "jazzhop",
            "beats to study",
            "beats to relax",
            // Sleep, white noise, ambient relaxation & meditation
            "sleep",
            "sleeping",
            "sleep music",
            "deep sleep",
            "sleep sounds",
            "ambient sleep",
            "white noise",
            "brown noise",
            "pink noise",
            "rain",
            "rain sounds",
            "nature sounds",
            "thunderstorm",
            "ocean waves",
            "asmr",
            "meditation",
            "guided meditation",
            "relaxation",
            "lullaby",
            "lullabies",
            "binaural",
            "binaural beats",
            "solfeggio",
            "healing",
            "spa",
            "zen",
            "insomnia",
        )

        val DefaultMetadataPhrases = setOf(
            "lofi",
            "lo-fi",
            "lo fi",
            "chillhop",
            "lofi girl",
            "chilledcow",
            "study beats",
            "beats to study",
            "beats to relax",
            "chill beats",
            "sleep music",
            "sleep sounds",
            "deep sleep",
            "white noise",
            "brown noise",
            "pink noise",
            "rain sounds",
            "ocean waves",
            "nature sounds",
            "binaural beats",
            "guided meditation",
            "delta waves",
            "theta waves",
            "asmr",
            "432hz",
            "528hz",
        )
    }
}
