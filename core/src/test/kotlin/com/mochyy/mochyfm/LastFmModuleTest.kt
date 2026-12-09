package com.mochyy.mochyfm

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder

class LastFmModuleTest {

    private class FakeStorage : ModuleStorage {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun set(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeHost(
        private val handler: (method: String, params: Map<String, String>) -> String,
    ) : ModuleHost {
        override val storage: ModuleStorage = FakeStorage()
        override val folder: File = File(System.getProperty("java.io.tmpdir"), "mochyfm-test")
        val logs = mutableListOf<String>()

        override fun log(message: String) {
            logs += message
        }

        override fun http(request: HttpRequest): HttpResponse {
            val query = request.url.substringAfter('?', "")
            val params = query.split('&')
                .filter { it.contains('=') }
                .associate { pair ->
                    val k = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
                    val v = URLDecoder.decode(pair.substringAfter('='), "UTF-8")
                    k to v
                }
            val method = params["method"].orEmpty()
            val body = handler(method, params)
            return HttpResponse(code = 200, body = body.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun `track id codec round trips and matches ServiceLinkResolver regex`() {
        val url = TrackIdCodec.buildTrackShareUrl("Nujabes", "Aruarian Dance")
        val extracted = Regex("[?&]i=([^&#]+)").find(url)?.groupValues?.get(1)
        assertNotNull(extracted)
        val decoded = TrackIdCodec.decodeTrackId(extracted!!)
        assertEquals("Nujabes" to "Aruarian Dance", decoded)
    }

    @Test
    fun `gate filter blocks lofi and sleep metadata without false positives`() {
        val filter = MusicGateFilter(enabled = true)
        assertTrue(filter.isGatedByMetadata("Midnight Study Beats", "Lofi Girl"))
        assertTrue(filter.isGatedByMetadata("Deep Sleep Rain Sounds", "Nature Audio"))
        assertTrue(filter.isGatedByMetadata("Brown Noise for Sleeping", "Sleep Lab"))
        assertFalse(filter.isGatedByMetadata("November Rain", "Guns N' Roses"))
        assertFalse(filter.isGatedByMetadata("Sleeping In", "The Postal Service"))
    }

    @Test
    fun `gate filter checks tag weights and custom tags`() {
        val filter = MusicGateFilter(enabled = true, customTagsRaw = "phonk, asmr")
        assertTrue(filter.isGatedByTags(listOf(LastFmTag("lo-fi", 85))))
        assertTrue(filter.isGatedByTags(listOf(LastFmTag("phonk", 40))))
        // Low-weight tag below threshold should not trigger gate
        assertFalse(filter.isGatedByTags(listOf(LastFmTag("sleep", 3), LastFmTag("indie rock", 100))))
        // Weightless tag in top 3 should trigger gate
        assertTrue(filter.isGatedByTags(listOf(LastFmTag("indie", 0), LastFmTag("lofi", 0))))
    }

    @Test
    fun `module declares Home and Queue capabilities and defaults gate to true`() {
        val module = LastFmModule()
        assertTrue(IntegrationCapability.MadeForYou in module.integrationCapabilities)
        assertTrue(IntegrationCapability.Recommendations in module.integrationCapabilities)
        assertTrue(IntegrationCapability.Radio in module.integrationCapabilities)
        assertTrue(IntegrationCapability.TopStats in module.integrationCapabilities)

        val gateField = module.fields.first { it.id == LastFmModule.FIELD_GATE_LOFI_SLEEP }
        assertEquals("true", gateField.default)
    }

    @Test
    fun `queue recommendations gate lofi and sleep by default and allow when disabled`() = runBlocking {
        val host = FakeHost { method, params ->
            when (method) {
                "track.getsimilar" -> """
                    {
                      "similartracks": {
                        "track": [
                          { "name": "Everything In Its Right Place", "artist": { "name": "Radiohead" }, "duration": "251" },
                          { "name": "Rainy Night Lofi", "artist": { "name": "Chillhop Music" }, "duration": "140" },
                          { "name": "Deep Sleep Drone", "artist": { "name": "Sleepy Ambient" }, "duration": "300" },
                          { "name": "Teardrop", "artist": { "name": "Massive Attack" }, "duration": "329" }
                        ]
                      }
                    }
                """.trimIndent()
                "track.gettoptags" -> when (params["track"]) {
                    "Deep Sleep Drone" -> """{ "toptags": { "tag": [{ "name": "sleep", "count": 100 }] } }"""
                    else -> """{ "toptags": { "tag": [{ "name": "electronic", "count": 90 }] } }"""
                }
                else -> """{}"""
            }
        }

        val module = LastFmModule()
        module.attach(host)
        assertTrue(module.accountState() is AccountState.SignedOut)

        module.onFields(
            mapOf(
                LastFmModule.FIELD_USERNAME to "ardo",
                LastFmModule.FIELD_API_KEY to "test_api_key_123",
            ),
        )
        assertTrue(module.accountState() is AccountState.SignedIn)

        val link = module.matchTrackLink("Daydreaming", listOf("Radiohead"))
        assertNotNull(link)
        val seedId = Regex("[?&]i=([^&#]+)").find(link!!)?.groupValues?.get(1)!!

        // Gate ON by default: excludes Chillhop Music (metadata) and Deep Sleep Drone (tag)
        val gatedRecs = module.recommendations(seedTracks = listOf(seedId), limit = 10)
        assertEquals(listOf("Everything In Its Right Place", "Teardrop"), gatedRecs.map { it.title })

        // Gate OFF: includes all 4
        module.onFields(mapOf(LastFmModule.FIELD_GATE_LOFI_SLEEP to "false"))
        val ungatedRecs = module.recommendations(seedTracks = listOf(seedId), limit = 10)
        assertEquals(4, ungatedRecs.size)
    }

    @Test
    fun `home personalizedShelves and topStats filter out lofi and sleep seeds`() = runBlocking {
        val host = FakeHost { method, params ->
            when (method) {
                "user.getrecenttracks" -> """
                    {
                      "recenttracks": {
                        "track": [
                          { "name": "Midnight Lofi Study", "artist": { "#text": "Lofi Girl" } },
                          { "name": "Pyramid Song", "artist": { "#text": "Radiohead" } }
                        ]
                      }
                    }
                """.trimIndent()
                "user.gettoptracks" -> """
                    {
                      "toptracks": {
                        "track": [
                          { "name": "White Noise Sleep", "artist": { "name": "Rain Maker" }, "duration": "600" },
                          { "name": "Weird Fishes", "artist": { "name": "Radiohead" }, "duration": "318" }
                        ]
                      }
                    }
                """.trimIndent()
                "user.gettopartists" -> """
                    {
                      "topartists": {
                        "artist": [
                          { "name": "Lofi Girl" },
                          { "name": "Radiohead" }
                        ]
                      }
                    }
                """.trimIndent()
                "track.getsimilar" -> """
                    {
                      "similartracks": {
                        "track": [
                          { "name": "Reckoner", "artist": { "name": "Radiohead" }, "duration": "290" },
                          { "name": "Sleepy Beats", "artist": { "name": "Lofi Chill" }, "duration": "120" }
                        ]
                      }
                    }
                """.trimIndent()
                "artist.getsimilar" -> """
                    {
                      "similarartists": {
                        "artist": [{ "name": "Thom Yorke" }]
                      }
                    }
                """.trimIndent()
                "artist.gettoptracks" -> """
                    {
                      "toptracks": {
                        "track": [{ "name": "Dawn Chorus", "artist": { "name": "Thom Yorke" }, "duration": "323" }]
                      }
                    }
                """.trimIndent()
                "track.gettoptags" -> """{ "toptags": { "tag": [{ "name": "alternative", "count": 90 }] } }"""
                "artist.gettoptags" -> when (params["artist"]) {
                    "Lofi Girl" -> """{ "toptags": { "tag": [{ "name": "lofi", "count": 100 }] } }"""
                    else -> """{ "toptags": { "tag": [{ "name": "alternative", "count": 90 }] } }"""
                }
                else -> """{}"""
            }
        }

        val module = LastFmModule()
        module.attach(host)
        module.onFields(
            mapOf(
                LastFmModule.FIELD_USERNAME to "ardo",
                LastFmModule.FIELD_API_KEY to "test_api_key_123",
            ),
        )

        val stats = module.topStats("short_term", 10)
        assertEquals(listOf("Weird Fishes"), stats.topTracks.map { it.title })
        assertEquals(listOf("Radiohead"), stats.topArtists.map { it.name })

        val shelves = module.personalizedShelves()
        assertEquals(2, shelves.size)
        // Shelf 1 seeded from Pyramid Song (skipped Midnight Lofi Study), and filtered out Sleepy Beats
        assertEquals("Inspired by Pyramid Song", shelves[0].title)
        assertEquals(listOf("Reckoner"), shelves[0].tracks.map { it.title })
        // Shelf 2 from Radiohead -> Thom Yorke
        assertEquals(listOf("Dawn Chorus"), shelves[1].tracks.map { it.title })

        // Verify persistence across re-attach
        val reloaded = LastFmModule()
        reloaded.attach(host)
        assertTrue(reloaded.accountState() is AccountState.SignedIn)
        assertNull(reloaded.gateFilter.customTags.firstOrNull())
    }
}
