package com.tastefm

import com.mochyy.mochymusic.module.IntegrationShelf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.time.ZoneId

enum class DayPeriod(val label: String, val shelfTitle: String, val shelfSubtitle: String) {
    MORNING("Morning", "Your Morning Soundtrack", "What you usually play in the morning"),
    AFTERNOON("Afternoon", "Afternoon Flow", "Picked for your afternoon listening"),
    EVENING("Evening", "Evening Mix", "Sounds for your evening"),
    LATE_NIGHT("Late Night", "Late Night Rotation", "What you gravitate toward late at night");

    companion object {
        fun fromHour(hour: Int): DayPeriod = when (hour) {
            in 5..11 -> MORNING
            in 12..16 -> AFTERNOON
            in 17..21 -> EVENING
            else -> LATE_NIGHT
        }
    }
}

/**
 * Curates varied, non-repetitive Home shelves based on time-of-day listening habits,
 * dynamically discovered user genres, collaborative filtering, and similar artists.
 */
object HomeCurator {

    private val IgnoredMetaTags = setOf(
        "seen live", "favorites", "favourite", "favourites", "albums i own",
        "under 2000 listeners", "my library", "all", "music", "spotify",
        "awesome", "love", "check out", "loved",
    )

    suspend fun buildShelves(
        provider: TasteProvider,
        username: String,
        gateFilter: MusicGateFilter,
        currentHour: Int = Instant.now().atZone(ZoneId.systemDefault()).hour,
        zoneId: ZoneId = ZoneId.systemDefault(),
        toIntegrationTrack: (TasteTrack) -> com.mochyy.mochymusic.module.IntegrationTrack,
    ): List<IntegrationShelf> {
        val (cfRecsRaw, recentRaw, shortArtistsRaw, longTracksRaw) = coroutineScope {
            val cfDef = async { provider.getPersonalizedRecommendations(username, limit = 16) }
            val recentDef = async { provider.getRecentTracks(username, limit = 30) }
            val artistsDef = async { provider.getTopArtists(username, "short_term", limit = 8) }
            val longDef = async { provider.getTopTracks(username, "long_term", limit = 8) }
            Quad(cfDef.await(), recentDef.await(), artistsDef.await(), longDef.await())
        }

        val shelves = mutableListOf<IntegrationShelf>()
        val seenTrackKeys = HashSet<String>()

        fun takeDiverse(tracks: List<TasteTrack>, max: Int = 8, maxPerArtist: Int = 2): List<TasteTrack> {
            val picked = mutableListOf<TasteTrack>()
            val artistCounts = HashMap<String, Int>()
            for (t in tracks) {
                val artistKey = t.artist.trim().lowercase()
                val trackKey = "$artistKey|${t.title.trim().lowercase()}"
                val count = artistCounts[artistKey] ?: 0
                if (count < maxPerArtist && seenTrackKeys.add(trackKey)) {
                    picked += t
                    artistCounts[artistKey] = count + 1
                    if (picked.size >= max) break
                }
            }
            return picked
        }

        // 1. Time-of-Day Shelf: find what the user listens to during this DayPeriod
        val period = DayPeriod.fromHour(currentHour)
        val periodTracksRaw = recentRaw.filter { track ->
            val ts = track.playedAtMs ?: return@filter false
            val hour = Instant.ofEpochMilli(ts).atZone(zoneId).hour
            DayPeriod.fromHour(hour) == period
        }.distinctBy { "${it.artist.trim().lowercase()}|${it.title.trim().lowercase()}" }.take(12)
        if (periodTracksRaw.isNotEmpty()) {
            val cleanPeriodSeeds = gateFilter.filterTracks(periodTracksRaw, provider, maxResults = 5)
                .distinctBy { it.artist.trim().lowercase() }
            val expandedPeriod = cleanPeriodSeeds.firstOrNull()?.let { seed ->
                provider.getSimilarTracks(seed.artist, seed.title, seed.recordingMbid, limit = 10)
            }.orEmpty()
            val combinedPeriod = (cleanPeriodSeeds + expandedPeriod)
            val periodPicked = takeDiverse(gateFilter.filterTracks(combinedPeriod, provider, maxResults = 12), max = 8)
            if (periodPicked.size >= 4) {
                shelves += IntegrationShelf(
                    id = "tfm_tod_${period.name.lowercase()}",
                    title = period.shelfTitle,
                    subtitle = period.shelfSubtitle,
                    kind = "tracks",
                    tracks = periodPicked.map(toIntegrationTrack),
                )
            }
        }

        // 2. Picked For You (Collaborative Filtering / Native Personalized Picks)
        if (cfRecsRaw.isNotEmpty()) {
            val cfClean = takeDiverse(gateFilter.filterTracks(cfRecsRaw, provider, maxResults = 16), max = 12)
            if (cfClean.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "tfm_for_you",
                    title = "Picked For You",
                    subtitle = "${provider.service.label} recommendations",
                    kind = "tracks",
                    tracks = cfClean.map(toIntegrationTrack),
                )
            }
        }

        // 3. Genre-Specific Shelves (discovered dynamically from user's top clean artists)
        val cleanArtists = gateFilter.filterArtists(shortArtistsRaw, provider, maxResults = 8)
        if (cleanArtists.isNotEmpty()) {
            val artistWithTags = coroutineScope {
                cleanArtists.map { artist ->
                    async {
                        val tags = provider.getArtistTags(artist.name, artist.mbid)
                            .map { it.name.trim().lowercase() }
                            .filter { tag ->
                                tag.length in 2..24 &&
                                    tag !in IgnoredMetaTags &&
                                    !gateFilter.isGatedByTags(listOf(TasteTag(tag, 100)))
                            }
                        artist to tags
                    }
                }.awaitAll()
            }

            val topGenres = artistWithTags
                .flatMap { (_, tags) -> tags.take(3) }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .map { it.key }
                .take(2)

            for (genre in topGenres) {
                val genreArtists = artistWithTags
                    .filter { (_, tags) -> genre in tags }
                    .map { it.first }
                    .take(3)
                val genreTracksRaw = coroutineScope {
                    genreArtists.map { artist ->
                        async {
                            val sim = provider.getSimilarArtists(artist.name, artist.mbid, limit = 2)
                            val own = provider.getArtistTopTracks(artist.name, artist.mbid, limit = 4)
                            val simTracks = sim.flatMap { provider.getArtistTopTracks(it.name, it.mbid, limit = 3) }
                            simTracks + own
                        }
                    }.awaitAll().flatten()
                }
                val genrePicked = takeDiverse(gateFilter.filterTracks(genreTracksRaw, provider, maxResults = 16), max = 12)
                if (genrePicked.isNotEmpty()) {
                    val displayGenre = genre.split(' ').joinToString(" ") { w ->
                        w.replaceFirstChar { c -> c.uppercase() }
                    }
                    shelves += IntegrationShelf(
                        id = "tfm_genre_${genre.replace(' ', '_')}",
                        title = "$displayGenre Mix",
                        subtitle = "From your ${provider.service.label} taste",
                        kind = "tracks",
                        tracks = genrePicked.map(toIntegrationTrack),
                    )
                }
            }
        }

        // 4. Inspired by a Recent Track (distinct from time-of-day seeds if possible)
        val cleanRecent = gateFilter.filterTracks(recentRaw, provider, maxResults = 6)
            .distinctBy { it.artist.trim().lowercase() }
        if (cleanRecent.isNotEmpty()) {
            val seed = cleanRecent.first()
            val similarRaw = provider.getSimilarTracks(seed.artist, seed.title, seed.recordingMbid, limit = 20)
            val similarPicked = takeDiverse(gateFilter.filterTracks(similarRaw, provider, maxResults = 16), max = 12)
            if (similarPicked.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "tfm_recent_mix",
                    title = "Inspired by ${seed.title}",
                    subtitle = "${provider.service.label} similar tracks",
                    kind = "tracks",
                    tracks = similarPicked.map(toIntegrationTrack),
                )
            }
        }

        // 5. Deep Cuts & Throwbacks (from all-time favorites)
        val cleanLong = gateFilter.filterTracks(longTracksRaw, provider, maxResults = 5)
        if (cleanLong.isNotEmpty()) {
            val seed = cleanLong.first()
            val throwbackRaw = provider.getSimilarTracks(seed.artist, seed.title, seed.recordingMbid, limit = 18)
            val throwbackPicked = takeDiverse(gateFilter.filterTracks(throwbackRaw, provider, maxResults = 16), max = 12)
            if (throwbackPicked.isNotEmpty()) {
                shelves += IntegrationShelf(
                    id = "tfm_throwbacks",
                    title = "Deep Cuts & Throwbacks",
                    subtitle = "Inspired by ${seed.title}",
                    kind = "tracks",
                    tracks = throwbackPicked.map(toIntegrationTrack),
                )
            }
        }

        return shelves
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
