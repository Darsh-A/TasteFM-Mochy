package com.tastefm

enum class TasteService(val id: String, val label: String, val requiresApiKey: Boolean) {
    LISTENBRAINZ("listenbrainz", "ListenBrainz", requiresApiKey = false),
    LASTFM("lastfm", "Last.fm", requiresApiKey = true),
    LIBREFM("librefm", "Libre.fm", requiresApiKey = false);

    companion object {
        fun fromId(id: String?): TasteService =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: LISTENBRAINZ
    }
}

data class TasteUserProfile(
    val username: String,
    val displayName: String? = null,
    val profileUrl: String? = null,
    val avatarUrl: String? = null,
    val country: String? = null,
    val playcount: Long? = null,
)

data class TasteTrack(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val url: String? = null,
    val playedAtMs: Long? = null,
    val recordingMbid: String? = null,
    val artistMbid: String? = null,
    val tags: List<TasteTag> = emptyList(),
    val popularityPercent: Double? = null,
    val releaseYear: Int? = null,
)

data class TasteArtist(
    val name: String,
    val url: String? = null,
    val artworkUrl: String? = null,
    val mbid: String? = null,
)

data class TasteTag(
    val name: String,
    val count: Int = 0,
)

/**
 * Common contract implemented by scrobble/taste backends (ListenBrainz, Last.fm, Libre.fm).
 */
interface TasteProvider {
    val service: TasteService

    fun configure(username: String, apiKey: String)
    fun clearCaches()

    suspend fun getUserProfile(username: String): TasteUserProfile?
    suspend fun getTopTracks(username: String, timeRange: String, limit: Int): List<TasteTrack>
    suspend fun getTopArtists(username: String, timeRange: String, limit: Int): List<TasteArtist>
    suspend fun getRecentTracks(username: String, limit: Int): List<TasteTrack>
    suspend fun getPersonalizedRecommendations(username: String, limit: Int): List<TasteTrack> = emptyList()

    suspend fun getSimilarTracks(artist: String, track: String, mbid: String? = null, limit: Int = 25): List<TasteTrack>
    suspend fun getSimilarArtists(artist: String, mbid: String? = null, limit: Int = 10): List<TasteArtist>
    suspend fun getArtistTopTracks(artist: String, mbid: String? = null, limit: Int = 10): List<TasteTrack>

    suspend fun getTrackTags(artist: String, track: String, mbid: String? = null): List<TasteTag>
    suspend fun getArtistTags(artist: String, mbid: String? = null): List<TasteTag>
    suspend fun getArtistTagsBatch(artists: List<TasteArtist>): Map<String, List<TasteTag>> = emptyMap()
    suspend fun getTracksByTags(
        tags: List<String>,
        popBegin: Int = 15,
        popEnd: Int = 85,
        limit: Int = 16,
    ): List<TasteTrack> = emptyList()
    suspend fun batchEnrichTracks(tracks: List<TasteTrack>): List<TasteTrack> = tracks
    suspend fun getLovedTracks(username: String, limit: Int = 20): List<TasteTrack> = emptyList()
    suspend fun getDislikedTracks(username: String, limit: Int = 25): List<TasteTrack> = emptyList()
    suspend fun getChartTopTracks(limit: Int = 20): List<TasteTrack> = emptyList()
}
