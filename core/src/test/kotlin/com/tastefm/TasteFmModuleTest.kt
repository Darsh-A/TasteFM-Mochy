package com.tastefm

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.IntegrationCapability
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TasteFmModuleTest {

    private class FakeStorage : ModuleStorage {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun set(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeHost(
        private val handler: (url: String) -> String,
    ) : ModuleHost {
        override val storage: ModuleStorage = FakeStorage()
        override val folder: File = File(System.getProperty("java.io.tmpdir"), "tastefm-test")
        override fun log(message: String) {}
        override fun http(request: HttpRequest): HttpResponse =
            HttpResponse(code = 200, body = handler(request.url).toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `track id codec round trips with optional mbid and matches ServiceLinkResolver`() {
        val url = TrackIdCodec.buildTrackShareUrl(
            TasteService.LISTENBRAINZ,
            "Radiohead",
            "Daydreaming",
            mbid = "a31ccadc-c294-4d45-95d4-863ad2679bfd",
        )
        val extracted = Regex("[?&]i=([^&#]+)").find(url)?.groupValues?.get(1)
        assertNotNull(extracted)
        val decoded = TrackIdCodec.decodeTrackId(extracted!!)
        assertEquals(DecodedTrackSeed("Radiohead", "Daydreaming", "a31ccadc-c294-4d45-95d4-863ad2679bfd"), decoded)
    }

    @Test
    fun `gate filter blocks lofi and sleep metadata without false positives`() {
        val filter = MusicGateFilter(enabled = true)
        assertTrue(filter.isGatedByMetadata("Midnight Study Beats", "Lofi Girl"))
        assertTrue(filter.isGatedByMetadata("Deep Sleep Rain Sounds", "Nature Audio"))
        assertFalse(filter.isGatedByMetadata("November Rain", "Guns N' Roses"))
        assertFalse(filter.isGatedByMetadata("Sleeping In", "The Postal Service"))
    }

    @Test
    fun `gate filter checks tag weights and custom tags`() {
        val filter = MusicGateFilter(enabled = true, customTagsRaw = "phonk, asmr")
        assertTrue(filter.isGatedByTags(listOf(TasteTag("lo-fi", 85))))
        assertTrue(filter.isGatedByTags(listOf(TasteTag("phonk", 40))))
        assertFalse(filter.isGatedByTags(listOf(TasteTag("sleep", 3), TasteTag("indie rock", 100))))
        assertTrue(filter.isGatedByTags(listOf(TasteTag("indie", 0), TasteTag("lofi", 0))))
    }

    @Test
    fun `module branding and capabilities are clean and gate defaults to true`() {
        val module = TasteFmModule()
        assertEquals("tastefm", module.info.id)
        assertEquals("TasteFM", module.info.name)
        assertFalse(module.info.name.contains("Mochy", ignoreCase = true))
        assertTrue(IntegrationCapability.MadeForYou in module.integrationCapabilities)
        assertTrue(IntegrationCapability.Recommendations in module.integrationCapabilities)
        assertTrue(IntegrationCapability.Radio in module.integrationCapabilities)
        assertTrue(IntegrationCapability.TopStats in module.integrationCapabilities)

        val gateField = module.fields.first { it.id == TasteFmModule.FIELD_GATE_LOFI_SLEEP }
        assertEquals("true", gateField.default)
        val serviceField = module.fields.first { it.id == TasteFmModule.FIELD_SERVICE }
        assertEquals(TasteService.LISTENBRAINZ.id, serviceField.default)
    }

    @Test
    fun `listenbrainz works without api key and gates lofi and sleep recommendations`() = runBlocking {
        val host = FakeHost { url ->
            when {
                url.contains("/cf/recommendation/user/") -> """
                    {
                      "payload": {
                        "mbids": [
                          { "recording_mbid": "rec-1" },
                          { "recording_mbid": "rec-2" }
                        ]
                      }
                    }
                """.trimIndent()
                url.contains("/metadata/recording/") -> """
                    {
                      "rec-1": {
                        "recording": { "name": "Everything In Its Right Place", "length": 251000 },
                        "artist": { "name": "Radiohead", "artists": [{ "artist_mbid": "art-1" }] },
                        "release": { "name": "Kid A", "caa_release_mbid": "rel-1" },
                        "tag": { "recording": [{ "tag": "electronic", "count": 4 }] }
                      },
                      "rec-2": {
                        "recording": { "name": "Cozy Rain Lofi", "length": 140000 },
                        "artist": { "name": "Chillhop Music", "artists": [{ "artist_mbid": "art-2" }] },
                        "release": { "name": "Sleep Beats", "caa_release_mbid": "rel-2" },
                        "tag": { "recording": [{ "tag": "lofi", "count": 5 }] }
                      }
                    }
                """.trimIndent()
                url.contains("/user/ardo/listens") -> """
                    {
                      "payload": {
                        "listens": [
                          {
                            "listened_at": 1700000000,
                            "track_metadata": {
                              "track_name": "Weird Fishes",
                              "artist_name": "Radiohead",
                              "additional_info": { "recording_mbid": "rec-seed", "artist_mbids": ["art-1"] }
                            }
                          }
                        ]
                      }
                    }
                """.trimIndent()
                url.contains("/stats/user/ardo/artists") -> """
                    { "payload": { "artists": [{ "artist_name": "Radiohead", "artist_mbid": "art-1" }] } }
                """.trimIndent()
                url.contains("/stats/user/ardo/recordings") -> """
                    { "payload": { "recordings": [{ "track_name": "Weird Fishes", "artist_name": "Radiohead", "recording_mbid": "rec-seed" }] } }
                """.trimIndent()
                url.contains("/similar-artists/json") -> """
                    [
                      { "name": "Thom Yorke", "artist_mbid": "art-3" }
                    ]
                """.trimIndent()
                url.contains("/similar-recordings/json") -> """
                    [
                      { "recording_mbid": "rec-sim-1", "recording_name": "Nude", "artist_credit_name": "Radiohead", "release_name": "In Rainbows" },
                      { "recording_mbid": "rec-sim-2", "recording_name": "Roads", "artist_credit_name": "Portishead", "release_name": "Dummy" },
                      { "recording_mbid": "rec-sim-3", "recording_name": "Teardrop", "artist_credit_name": "Massive Attack", "release_name": "Mezzanine" },
                      { "recording_mbid": "rec-sim-4", "recording_name": "Glory Box", "artist_credit_name": "Portishead", "release_name": "Dummy" }
                    ]
                """.trimIndent()
                url.contains("/popularity/top-recordings-for-artist/") -> """
                    [
                      { "recording_name": "Dawn Chorus", "artist_name": "Thom Yorke", "recording_mbid": "rec-4", "length": 323000 }
                    ]
                """.trimIndent()
                url.contains("musicbrainz.org/ws/2/recording/") -> """
                    {
                      "recordings": [
                        { "id": "rec-4", "title": "Dawn Chorus", "length": 323000 }
                      ]
                    }
                """.trimIndent()
                url.contains("musicbrainz.org/ws/2/artist/") -> """{ "tags": [{ "name": "alternative", "count": 5 }] }"""
                else -> """{}"""
            }
        }

        val module = TasteFmModule()
        module.attach(host)
        // SignedOut until username is provided
        assertTrue(module.accountState() is AccountState.SignedOut)

        // ListenBrainz needs ONLY username (no API key!)
        module.onFields(mapOf(TasteFmModule.FIELD_USERNAME to "ardo"))
        assertEquals(AccountState.SignedIn("ListenBrainz: ardo"), module.accountState())

        val shelves = module.personalizedShelves()
        assertTrue(shelves.isNotEmpty())
        val forYou = shelves.first { it.id == "tfm_for_you" }
        assertTrue("Expected clean CF track in Picked For You", forYou.tracks.any { it.title == "Everything In Its Right Place" })
        assertTrue("Expected lofi track to be gated out across all shelves", shelves.flatMap { it.tracks }.none { it.title == "Cozy Rain Lofi" })

        // Disable gate -> Cozy Rain Lofi is allowed in
        module.onFields(mapOf(TasteFmModule.FIELD_GATE_LOFI_SLEEP to "false"))
        val ungatedShelves = module.personalizedShelves()
        assertTrue("Expected ungated shelves to allow Cozy Rain Lofi", ungatedShelves.flatMap { it.tracks }.any { it.title == "Cozy Rain Lofi" })
    }

    @Test
    fun `lastfm requires api key while librefm does not`() = runBlocking {
        val host = FakeHost { """{ "similartracks": { "track": [{ "name": "Teardrop", "artist": { "name": "Massive Attack" } }] }, "toptags": { "tag": [{ "name": "trip-hop", "count": 90 }] } }""" }
        val module = TasteFmModule()
        module.attach(host)

        module.onFields(
            mapOf(
                TasteFmModule.FIELD_SERVICE to TasteService.LASTFM.id,
                TasteFmModule.FIELD_USERNAME to "ardo",
                TasteFmModule.FIELD_API_KEY to "",
            ),
        )
        assertTrue(module.accountState() is AccountState.SignedOut)

        module.onFields(mapOf(TasteFmModule.FIELD_API_KEY to "lfm_key_123"))
        assertEquals(AccountState.SignedIn("Last.fm: ardo"), module.accountState())

        module.onFields(
            mapOf(
                TasteFmModule.FIELD_SERVICE to TasteService.LIBREFM.id,
                TasteFmModule.FIELD_API_KEY to "",
            ),
        )
        assertEquals(AccountState.SignedIn("Libre.fm: ardo"), module.accountState())
        val recs = module.recommendations(seedTracks = listOf(TrackIdCodec.encodeTrackId("Portishead", "Roads")), limit = 5)
        assertEquals(listOf("Teardrop"), recs.map { it.title })
    }

    @Test
    fun `home curator builds time-of-day and genre shelves without duplicates`() = runBlocking {
        val lateNightTs = java.time.ZonedDateTime.of(2026, 12, 10, 23, 30, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val morningTs = java.time.ZonedDateTime.of(2026, 12, 10, 8, 30, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli()

        val fakeProvider = object : TasteProvider {
            override val service = TasteService.LISTENBRAINZ
            override fun configure(username: String, apiKey: String) {}
            override fun clearCaches() {}
            override suspend fun getUserProfile(username: String) = null
            override suspend fun getTopTracks(username: String, timeRange: String, limit: Int) = emptyList<TasteTrack>()
            override suspend fun getTopArtists(username: String, timeRange: String, limit: Int) = listOf(
                TasteArtist("Radiohead", mbid = "a1"),
                TasteArtist("Portishead", mbid = "a2"),
            )
            override suspend fun getRecentTracks(username: String, limit: Int) = listOf(
                TasteTrack("All I Need", "Radiohead", playedAtMs = lateNightTs),
                TasteTrack("Morning Bell", "Radiohead", playedAtMs = morningTs),
            )
            override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int) = listOf(
                TasteTrack("Nude", "Radiohead"),
                TasteTrack("Roads", "Portishead"),
                TasteTrack("Teardrop", "Massive Attack"),
                TasteTrack("Glory Box", "Portishead"),
                TasteTrack("Angel", "Massive Attack"),
            )
            override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int) = emptyList<TasteArtist>()
            override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int) = when (artist) {
                "Radiohead" -> listOf(TasteTrack("Reckoner", "Radiohead"))
                "Portishead" -> listOf(TasteTrack("Glory Box", "Portishead"))
                else -> emptyList()
            }
            override suspend fun getTrackTags(artist: String, track: String, mbid: String?) = listOf(TasteTag("electronic", 90))
            override suspend fun getArtistTags(artist: String, mbid: String?) = listOf(TasteTag("electronic", 90))
        }

        val shelves = HomeCurator.buildShelves(
            provider = fakeProvider,
            username = "ardo",
            gateFilter = MusicGateFilter(enabled = true),
            config = AlgorithmConfig(chronotype = Chronotype.STANDARD),
            currentHour = 23,
            isWeekend = false,
            zoneId = java.time.ZoneOffset.UTC,
            toIntegrationTrack = { t ->
                com.mochyy.mochymusic.module.IntegrationTrack(title = t.title, artist = t.artist)
            },
        )

        assertTrue(shelves.any { it.id == "tfm_tod_night" && it.title == "Night Unwind" })
        assertTrue(shelves.any { it.id == "tfm_focus" && it.title == "Electronic Mix" })
        val allTitles = shelves.flatMap { s -> s.tracks.map { "${it.artist}|${it.title}" } }
        assertEquals(allTitles.size, allTitles.distinct().size)
    }

    @Test
    fun `topStats most played gates lofi tracks even when only artist has lofi tag`() = runBlocking {
        val fakeProvider = object : TasteProvider {
            override val service = TasteService.LISTENBRAINZ
            override fun configure(username: String, apiKey: String) {}
            override fun clearCaches() {}
            override suspend fun getUserProfile(username: String) = null
            override suspend fun getTopTracks(username: String, timeRange: String, limit: Int) = listOf(
                TasteTrack("Night Walk", "Jinsang", tags = listOf(TasteTag("instrumental", 80))),
                TasteTrack("Nude", "Radiohead", tags = listOf(TasteTag("alternative", 90))),
            )
            override suspend fun getTopArtists(username: String, timeRange: String, limit: Int) = listOf(
                TasteArtist("Jinsang"),
                TasteArtist("Radiohead"),
            )
            override suspend fun getRecentTracks(username: String, limit: Int) = emptyList<TasteTrack>()
            override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int) = emptyList<TasteTrack>()
            override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int) = emptyList<TasteArtist>()
            override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int) = emptyList<TasteTrack>()
            override suspend fun getTrackTags(artist: String, track: String, mbid: String?) = emptyList<TasteTag>()
            override suspend fun getArtistTags(artist: String, mbid: String?) = when (artist) {
                "Jinsang" -> listOf(TasteTag("lofi", 95))
                else -> listOf(TasteTag("alternative", 90))
            }
        }

        val module = TasteFmModule(customProviders = mapOf(TasteService.LISTENBRAINZ to fakeProvider))
        module.attach(FakeHost { "{}" })
        module.onFields(mapOf(TasteFmModule.FIELD_USERNAME to "ardo"))

        val shortStats = module.topStats("short_term", 10)
        assertEquals(listOf("Nude"), shortStats.topTracks.map { it.title })
        assertEquals(listOf("Radiohead"), shortStats.topArtists.map { it.name })

        val longStats = module.topStats("long_term", 10)
        assertEquals(listOf("Nude"), longStats.topTracks.map { it.title })
    }

    @Test
    fun `bridgedModule over moduleSide round trips fields accountState personalizedShelves and topStats for LastFm`() = runBlocking {
        val storage = mutableMapOf<String, String>()
        val side = com.mochyy.mochymusic.module.bridge.ModuleSide()
        val bridged = com.mochyy.mochymusic.module.bridge.BridgedModule.open(side, "com.tastefm.TasteFmModule")
        assertTrue(bridged.supportsServiceIntegration)
        assertEquals(TasteFmModule.ICON_URL, bridged.icon)
        assertTrue(IntegrationCapability.MadeForYou in bridged.integrationCapabilities)
        assertTrue(IntegrationCapability.Recommendations in bridged.integrationCapabilities)

        bridged.attach(object : ModuleHost {
            override val storage: ModuleStorage = object : ModuleStorage {
                override fun get(key: String): String? = storage[key]
                override fun set(key: String, value: String?) {
                    if (value == null) storage.remove(key) else storage[key] = value
                }
            }
            override val folder: File = File(System.getProperty("java.io.tmpdir"), "tastefm-bridge-test")
            override fun log(message: String) {}
            override fun http(request: HttpRequest): HttpResponse {
                val url = request.url
                val payload = when {
                    "user.gettoptracks" in url -> """{"toptracks":{"track":[
                        {"name":"Weird Fishes","duration":"318","artist":{"name":"Radiohead"}},
                        {"name":"Reckoner","duration":"290","artist":{"name":"Radiohead"}},
                        {"name":"Nude","duration":"255","artist":{"name":"Radiohead"}},
                        {"name":"All I Need","duration":"228","artist":{"name":"Radiohead"}}
                    ]}}"""
                    "user.gettopartists" in url -> """{"topartists":{"artist":[{"name":"Radiohead"},{"name":"Portishead"}]}}"""
                    "user.getrecenttracks" in url -> """{"recenttracks":{"track":[
                        {"name":"Weird Fishes","artist":{"#text":"Radiohead"},"date":{"uts":"1796830000"}},
                        {"name":"Roads","artist":{"#text":"Portishead"},"date":{"uts":"1796829000"}}
                    ]}}"""
                    "track.getsimilar" in url -> """{"similartracks":{"track":[
                        {"name":"Everything In Its Right Place","duration":"251","artist":{"name":"Radiohead"}},
                        {"name":"Teardrop","duration":"329","artist":{"name":"Massive Attack"}},
                        {"name":"Glory Box","duration":"305","artist":{"name":"Portishead"}},
                        {"name":"Angel","duration":"379","artist":{"name":"Massive Attack"}}
                    ]}}"""
                    "artist.getsimilar" in url -> """{"similarartists":{"artist":[{"name":"Thom Yorke"}]}}"""
                    "artist.gettoptracks" in url -> """{"toptracks":{"track":[
                        {"name":"Dawn Chorus","duration":"323","artist":{"name":"Thom Yorke"}},
                        {"name":"Hearing Damage","duration":"304","artist":{"name":"Thom Yorke"}}
                    ]}}"""
                    "track.gettoptags" in url -> """{"toptags":{"tag":[{"name":"alternative","count":90}]}}"""
                    "artist.gettoptags" in url -> """{"toptags":{"tag":[{"name":"alternative","count":90}]}}"""
                    "chart.gettoptracks" in url -> """{"tracks":{"track":[
                        {"name":"Karma Police","duration":"264","artist":{"name":"Radiohead"}},
                        {"name":"Black Star","duration":"247","artist":{"name":"Radiohead"}},
                        {"name":"The Rip","duration":"269","artist":{"name":"Portishead"}},
                        {"name":"Sour Times","duration":"251","artist":{"name":"Portishead"}}
                    ]}}"""
                    else -> "{}"
                }
                return HttpResponse(200, payload.toByteArray(Charsets.UTF_8))
            }
        })

        bridged.onFields(
            mapOf(
                "service" to "lastfm",
                "username" to "ardo",
                "api_key" to "abc123",
                "gate_lofi_sleep" to "true",
                "gate_top_stats" to "true",
                "custom_gated_tags" to "",
            ),
        )
        assertEquals(AccountState.SignedIn("Last.fm: ardo"), bridged.accountState())

        val shelves = bridged.personalizedShelves()
        assertTrue("Expected non-empty shelves over BridgedModule, got $shelves", shelves.isNotEmpty())

        val stats = bridged.topStats("short_term", 12)
        assertEquals(4, stats.topTracks.size)

        val link = bridged.matchTrackLink("Daydreaming", listOf("Radiohead"))
        assertNotNull(link)
        val seedId = Regex("[?&]i=([^&#]+)").find(link!!)?.groupValues?.get(1)!!
        val recs = bridged.recommendations(seedTracks = listOf(seedId), limit = 10)
        assertTrue("Expected non-empty recommendations over BridgedModule", recs.isNotEmpty())

        bridged.close()
    }

    @Test
    fun `listenbrainz derives topStats and shelves from recent listens when stats return 204`() = runBlocking {
        val host = object : ModuleHost {
            override val storage: ModuleStorage = FakeStorage()
            override val folder: File = File(System.getProperty("java.io.tmpdir"), "tastefm-204-test")
            override fun log(message: String) {}
            override fun http(request: HttpRequest): HttpResponse {
                val url = request.url
                return when {
                    "/stats/user/" in url || "/cf/recommendation/" in url ->
                        HttpResponse(code = 204, body = ByteArray(0))
                    "/user/Ardowo/listens" in url -> HttpResponse(
                        code = 200,
                        body = """
                            {
                              "payload": {
                                "listens": [
                                  { "listened_at": 1796834384, "track_metadata": { "artist_name": "Laufey", "track_name": "From the Start", "additional_info": { "lastfm_artist_mbid": "art-laufey" } } },
                                  { "listened_at": 1796834000, "track_metadata": { "artist_name": "Laufey", "track_name": "From the Start", "additional_info": { "lastfm_artist_mbid": "art-laufey" } } },
                                  { "listened_at": 1796833000, "track_metadata": { "artist_name": "Laufey", "track_name": "Promise", "additional_info": { "lastfm_artist_mbid": "art-laufey" } } },
                                  { "listened_at": 1796832000, "track_metadata": { "artist_name": "Radiohead", "track_name": "Weird Fishes" } },
                                  { "listened_at": 1796831000, "track_metadata": { "artist_name": "Ghen", "track_name": "Mensagem de Amor" } }
                                ]
                              }
                            }
                        """.trimIndent().toByteArray(Charsets.UTF_8),
                    )
                    "/similar-artists/json" in url -> HttpResponse(
                        code = 200,
                        body = """[{"name":"dodie","artist_mbid":"art-dodie"},{"name":"Lizzy McAlpine","artist_mbid":"art-lizzy"}]""".toByteArray(Charsets.UTF_8),
                    )
                    "/popularity/top-recordings-for-artist/" in url -> HttpResponse(
                        code = 200,
                        body = """[
                            {"recording_name":"She","artist_name":"dodie","recording_mbid":"r1","tags":[{"tag":"indie pop","count":2}]},
                            {"recording_name":"ceilings","artist_name":"Lizzy McAlpine","recording_mbid":"r2","tags":[{"tag":"indie folk","count":2}]},
                            {"recording_name":"From the Start","artist_name":"Laufey","recording_mbid":"r3","tags":[{"tag":"bossa nova","count":2}]},
                            {"recording_name":"Promise","artist_name":"Laufey","recording_mbid":"r4","tags":[{"tag":"bossa nova","count":2}]}
                        ]""".toByteArray(Charsets.UTF_8),
                    )
                    "musicbrainz.org/ws/2/artist/" in url -> HttpResponse(
                        code = 200,
                        body = """{"tags":[{"name":"jazz pop","count":4}]}""".toByteArray(Charsets.UTF_8),
                    )
                    else -> HttpResponse(code = 200, body = "{}".toByteArray(Charsets.UTF_8))
                }
            }
        }

        val module = TasteFmModule()
        module.attach(host)
        module.onFields(
            mapOf(
                TasteFmModule.FIELD_SERVICE to TasteService.LISTENBRAINZ.id,
                TasteFmModule.FIELD_USERNAME to "Ardowo",
                TasteFmModule.FIELD_API_KEY to "sample-token",
            ),
        )

        val stats = module.topStats("short_term", 5)
        assertEquals("From the Start", stats.topTracks.first().title)
        assertEquals("Laufey", stats.topArtists.first().name)

        val shelves = module.personalizedShelves()
        assertTrue("Expected non-empty shelves even when LB stats return 204", shelves.isNotEmpty())
    }

    @Test
    fun `tunable discovery mode, instagram keyword boost, and universal time-of-day vibe work as expected`() = runBlocking {
        val fakeProvider = object : TasteProvider {
            override val service = TasteService.LISTENBRAINZ
            override fun configure(username: String, apiKey: String) {}
            override fun clearCaches() {}
            override suspend fun getUserProfile(username: String) = null
            override suspend fun getTopTracks(username: String, timeRange: String, limit: Int) = listOf(
                TasteTrack("Overplayed Hit", "Known Artist"),
            )
            override suspend fun getTopArtists(username: String, timeRange: String, limit: Int) = listOf(
                TasteArtist("Known Artist", mbid = "ka-1"),
            )
            override suspend fun getRecentTracks(username: String, limit: Int) = listOf(
                TasteTrack("Overplayed Hit", "Known Artist"),
                TasteTrack("Another Old One", "Known Artist"),
            )
            override suspend fun getPersonalizedRecommendations(username: String, limit: Int) = listOf(
                TasteTrack("Overplayed Hit", "Known Artist"),
                TasteTrack("Familiar Echo", "Known Artist"),
            )
            override suspend fun getSimilarTracks(artist: String, track: String, mbid: String?, limit: Int) = listOf(
                TasteTrack("Neon Pulse", "Fresh Synth Act", tags = listOf(TasteTag("synthpop", 90)), popularityPercent = 28.0),
                TasteTrack("Old Comfort", "Known Artist", tags = listOf(TasteTag("pop", 90)), popularityPercent = 92.0),
            )
            override suspend fun getSimilarArtists(artist: String, mbid: String?, limit: Int) = listOf(
                TasteArtist("Fresh Synth Act"),
                TasteArtist("Undiscovered Dream"),
            )
            override suspend fun getArtistTopTracks(artist: String, mbid: String?, limit: Int) = when (artist) {
                "Fresh Synth Act" -> listOf(
                    TasteTrack("Starlight Arcade", "Fresh Synth Act", tags = listOf(TasteTag("synthpop", 95)), popularityPercent = 22.0),
                )
                "Undiscovered Dream" -> listOf(
                    TasteTrack("Haze Mirror", "Undiscovered Dream", tags = listOf(TasteTag("dream pop", 88)), popularityPercent = 18.0),
                )
                else -> emptyList()
            }
            override suspend fun getTracksByTags(tags: List<String>, popBegin: Int, popEnd: Int, limit: Int): List<TasteTrack> =
                tags.flatMap { tag ->
                    when (tag) {
                        "city pop" -> listOf(
                            TasteTrack("Tokyo Expressway", "New City Artist", tags = listOf(TasteTag("city pop", 95)), popularityPercent = 30.0),
                            TasteTrack("Blocked Lofi Song", "Lo-Fi Maker", tags = listOf(TasteTag("lofi", 95), TasteTag("city pop", 50))),
                        )
                        "funk", "alt-pop", "indie rock", "electropop", "nu-disco", "pop" -> listOf(
                            TasteTrack("Afternoon Groove", "Sunny Funk Band", tags = listOf(TasteTag("funk", 90))),
                            TasteTrack("Midday Spark", "Crisp Indie Act", tags = listOf(TasteTag("alt-pop", 85))),
                            TasteTrack("Solar Beat", "Electro Collective", tags = listOf(TasteTag("electropop", 85))),
                        )
                        else -> emptyList()
                    }
                }
            override suspend fun getTrackTags(artist: String, track: String, mbid: String?) = emptyList<TasteTag>()
            override suspend fun getArtistTags(artist: String, mbid: String?) = listOf(TasteTag("indie", 80))
        }

        // Pure Discovery + Boosted Word ("city pop") + Universal Afternoon Vibe (even with no afternoon listens!)
        val config = AlgorithmConfig(
            discoveryMode = DiscoveryMode.DISCOVERY_ONLY,
            vibeFocus = VibeFocus.AUTO,
            todMode = TimeOfDayMode.UNIVERSAL_VIBE,
            repDecay = RepetitionDecay.FRESH,
            boostVibesRaw = "city pop",
        )
        val shelves = HomeCurator.buildShelves(
            provider = fakeProvider,
            username = "ardo",
            gateFilter = MusicGateFilter(enabled = true),
            config = config,
            currentHour = 14,
            zoneId = java.time.ZoneOffset.UTC,
            toIntegrationTrack = { com.mochyy.mochymusic.module.IntegrationTrack(title = it.title, artist = it.artist) },
        )

        val allTracks = shelves.flatMap { it.tracks }
        assertTrue("Expected boosted 'city pop' shelf", shelves.any { it.id == "tfm_focus" && it.title.contains("City Pop") })
        assertTrue("Expected Tokyo Expressway in curated picks", allTracks.any { it.title == "Tokyo Expressway" })
        assertTrue("Lofi track must remain gated even if tagged city pop", allTracks.none { it.title == "Blocked Lofi Song" })
        assertTrue("Universal Afternoon Momentum shelf must appear without clock listens", shelves.any { it.id == "tfm_tod_afternoon" && it.title == "Afternoon Momentum" })
        // DISCOVERY_ONLY excludes Overplayed Hit / Known Artist
        assertTrue("DISCOVERY_ONLY should prioritize unseen artists over Overplayed Hit", shelves.first { it.id == "tfm_for_you" }.tracks.none { it.artist == "Known Artist" })
    }

    @Test
    fun `http cache coalesces concurrent requests and caches 204 stats`() = runBlocking {
        var statsCalls = 0
        var listensCalls = 0
        var lbRadioCalls = 0
        val host = object : ModuleHost {
            override val storage: ModuleStorage = FakeStorage()
            override val folder: File = File(System.getProperty("java.io.tmpdir"), "tastefm-cache-test")
            override fun log(message: String) {}
            override fun http(request: HttpRequest): HttpResponse {
                val url = request.url
                return when {
                    "/stats/user/" in url || "/cf/recommendation/" in url -> {
                        statsCalls++
                        HttpResponse(204, ByteArray(0))
                    }
                    "/user/ardo/listens" in url -> {
                        listensCalls++
                        HttpResponse(
                            200,
                            """{"payload":{"listens":[{"listened_at":1796834384,"track_metadata":{"artist_name":"Laufey","track_name":"From the Start","additional_info":{"recording_mbid":"r1","artist_mbids":["a1"]}}}]}}""".toByteArray(Charsets.UTF_8),
                        )
                    }
                    "/lb-radio/tags" in url -> {
                        lbRadioCalls++
                        HttpResponse(
                            200,
                            """[{"percent":40.0,"recording_mbid":"rec-lb-1"},{"percent":45.0,"recording_mbid":"rec-lb-2"}]""".toByteArray(Charsets.UTF_8),
                        )
                    }
                    "/metadata/recording/" in url -> HttpResponse(
                        200,
                        """{"rec-lb-1":{"recording":{"name":"Fresh Gem","length":210000},"artist":{"name":"New Indie Act","artists":[{"artist_mbid":"a-new"}]},"release":{"name":"EP","caa_release_mbid":"rel-new"},"tag":{"artist":[{"tag":"indie pop","count":3}]}},"rec-lb-2":{"recording":{"name":"Another Gem","length":200000},"artist":{"name":"Second Act","artists":[{"artist_mbid":"a-2"}]},"release":{"name":"LP","caa_release_mbid":"rel-2"},"tag":{"artist":[{"tag":"indie pop","count":2}]}}}""".toByteArray(Charsets.UTF_8),
                    )
                    "musicbrainz.org/ws/2/artist/" in url -> HttpResponse(200, """{"tags":[{"name":"indie pop","count":5}]}""".toByteArray(Charsets.UTF_8))
                    else -> HttpResponse(200, "{}".toByteArray(Charsets.UTF_8))
                }
            }
        }

        val module = TasteFmModule()
        module.attach(host)
        module.onFields(mapOf(TasteFmModule.FIELD_USERNAME to "ardo"))

        val stats = module.topStats("short_term", 5)
        assertEquals("Laufey", stats.topArtists.first().name)
        val shelves = module.personalizedShelves()
        assertTrue(shelves.isNotEmpty())

        // listens?count=100 from topStats fallback + listens?count=50 from HomeCurator should only be called once each;
        // stats 204 should be cached negatively so repeated stats calls don't re-hit the network!
        module.topStats("short_term", 5)
        assertEquals("All recent listens calls should coalesce into 1 network request", 1, listensCalls)
        assertTrue("Expected stats 204 responses to be cached", statsCalls <= 3)
        assertTrue("Expected lb-radio/tags to be used for fast discovery", lbRadioCalls >= 1)
    }

    @Test
    fun `sandwich strategy places familiar anchor inside discovery sequence with smooth tag flow`() {
        val profile = TasteProfile.build(
            recentTracks = emptyList(),
            topArtists = listOf(TasteArtist("Known Band")),
            artistTagsMap = emptyMap(),
            currentPeriod = DayPeriod.AFTERNOON,
            zoneId = java.time.ZoneOffset.UTC,
            gateFilter = MusicGateFilter(enabled = true),
        )
        val candidates = listOf(
            CandidateTrack(TasteTrack("Spark 1", "New Act A", tags = listOf(TasteTag("synthpop", 90))), CandidateSource.BOOSTED_TAG, score = 7.0),
            CandidateTrack(TasteTrack("Spark 2", "New Act B", tags = listOf(TasteTag("synthpop", 90))), CandidateSource.BOOSTED_TAG, score = 6.6),
            CandidateTrack(TasteTrack("Trusted Anchor", "Known Band", tags = listOf(TasteTag("synthpop", 90))), CandidateSource.SIMILAR_TRACK, score = 4.5),
            CandidateTrack(TasteTrack("Spark 3", "New Act C", tags = listOf(TasteTag("indie", 90))), CandidateSource.VIBE_LENS, score = 6.2),
            CandidateTrack(TasteTrack("Spark 4", "New Act D", tags = listOf(TasteTag("synthpop", 90))), CandidateSource.VIBE_LENS, score = 5.9),
        )

        val picked = TasteAlgorithm.selectDiverse(
            scored = candidates,
            seenTrackKeys = HashSet(),
            max = 5,
            maxPerArtist = 1,
            profile = profile,
            sandwichFamiliarity = true,
            discoveryMode = DiscoveryMode.ADVENTUROUS,
            smoothFlow = true,
        )

        assertEquals(5, picked.size)
        // Slot 0 picks highest scoring fresh discovery, slot 1 ("bread") places Known Band anchor!
        assertEquals("Spark 1", picked[0].title)
        assertEquals("Trusted Anchor", picked[1].title)
    }

    @Test
    fun `5-block chronotype shift, weekend tags, era lens, adaptive novelty, feedback, and muted artists work together`() = runBlocking {
        // Chronotype Night Owl (-2h) shifts 22:00 (NIGHT) into 20:00 (EVENING)
        val nightOwlHour = TasteAlgorithm.effectiveHour(22, -2)
        assertEquals(DayPeriod.EVENING, DayPeriod.fromHour(nightOwlHour))
        assertEquals(DayPeriod.LATE_NIGHT, DayPeriod.fromHour(1))
        assertTrue(DayPeriod.MORNING.vibeTagsFor(isWeekend = true) != DayPeriod.MORNING.vibeTagsFor(isWeekend = false))

        // Auto-detect Night Owl when >=40% of timestamps occur between 22:00 and 04:59 UTC
        val midnightTs = java.time.ZonedDateTime.of(2026, 12, 10, 1, 0, 0, 0, java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val nightListens = (1..8).map { TasteTrack("Track $it", "Artist $it", playedAtMs = midnightTs) }
        assertEquals(-2, TasteAlgorithm.detectChronotypeShiftHours(Chronotype.AUTO, nightListens, java.time.ZoneOffset.UTC))

        // Feedback + Muted Artists + Era Preference scoring
        val profile = TasteProfile.build(
            recentTracks = listOf(TasteTrack("Session Song", "Session Artist", tags = listOf(TasteTag("alt-pop", 80)))),
            topArtists = listOf(TasteArtist("Core Artist")),
            artistTagsMap = emptyMap(),
            currentPeriod = DayPeriod.AFTERNOON,
            zoneId = java.time.ZoneOffset.UTC,
            gateFilter = MusicGateFilter(enabled = true),
            lovedTracks = listOf(TasteTrack("Beloved", "Loved Artist", tags = listOf(TasteTag("dream pop", 90)))),
            dislikedTracks = listOf(TasteTrack("Skip This", "Disliked Artist", tags = listOf(TasteTag("dubstep", 90)))),
        )
        val cfg = AlgorithmConfig(
            discoveryMode = DiscoveryMode.BALANCED,
            eraPreference = EraPreference.RECENT,
            adaptiveExploration = true,
        )

        val lovedRecentScore = TasteAlgorithm.scoreCandidate(
            track = TasteTrack("New Dream", "Loved Artist", releaseYear = 2024, tags = listOf(TasteTag("dream pop", 80))),
            source = CandidateSource.SIMILAR_ARTIST,
            profile = profile,
            config = cfg,
            activeBoostWords = emptyList(),
            activeVibeTags = emptySet(),
            period = DayPeriod.AFTERNOON,
            isWeekend = true,
        )
        val dislikedClassicScore = TasteAlgorithm.scoreCandidate(
            track = TasteTrack("Old Wub", "Disliked Artist", releaseYear = 1995, tags = listOf(TasteTag("dubstep", 80))),
            source = CandidateSource.SIMILAR_ARTIST,
            profile = profile,
            config = cfg,
            activeBoostWords = emptyList(),
            activeVibeTags = emptySet(),
            period = DayPeriod.NIGHT,
            isWeekend = false,
        )
        assertTrue("Loved + Recent + Afternoon/Weekend must outscore Disliked + Wrong Era", lovedRecentScore > dislikedClassicScore + 6.0)

        // Muted artist gate blocks explicitly muted artist even when Lo-fi/Sleep gate is off
        val mutedGate = MusicGateFilter(enabled = false, mutedArtistsRaw = "Imagine Dragons")
        assertTrue(mutedGate.isMutedArtist("Imagine Dragons"))
        assertFalse(mutedGate.isMutedArtist("Radiohead"))
    }

    @Test
    fun `listenbrainz batches artist tags in one metadata call without hitting musicbrainz`() = runBlocking {
        var batchCalls = 0
        var mbCalls = 0
        val host = object : ModuleHost {
            override val storage: ModuleStorage = FakeStorage()
            override val folder: File = File(System.getProperty("java.io.tmpdir"), "tastefm-batch-artist-test")
            override fun log(message: String) {}
            override fun http(request: HttpRequest): HttpResponse {
                val url = request.url
                return when {
                    "/1/metadata/artist/" in url -> {
                        batchCalls++
                        HttpResponse(
                            200,
                            """
                                [
                                  {"artist_mbid":"a-clean","name":"Laufey","tag":{"artist":[{"tag":"bossa nova","count":5}]}},
                                  {"artist_mbid":"a-lofi","name":"Sleep Beats","tag":{"artist":[{"tag":"lofi","count":10}]}}
                                ]
                            """.trimIndent().toByteArray(Charsets.UTF_8),
                        )
                    }
                    "musicbrainz.org" in url -> {
                        mbCalls++
                        HttpResponse(503, ByteArray(0))
                    }
                    else -> HttpResponse(200, "{}".toByteArray(Charsets.UTF_8))
                }
            }
        }

        val provider = ListenBrainzProvider(hostProvider = { host })
        val gate = MusicGateFilter(enabled = true)
        val filtered = gate.filterArtists(
            artists = listOf(
                TasteArtist("Laufey", mbid = "a-clean"),
                TasteArtist("Sleep Beats", mbid = "a-lofi"),
            ),
            provider = provider,
        )

        assertEquals(listOf("Laufey"), filtered.map { it.name })
        assertEquals(1, batchCalls)
        assertEquals(0, mbCalls)
    }
}
