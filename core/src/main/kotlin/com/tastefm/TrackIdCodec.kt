package com.tastefm

import java.net.URLEncoder
import java.util.Base64

data class DecodedTrackSeed(
    val artist: String,
    val title: String,
    val mbid: String? = null,
)

data class DecodedArtistSeed(
    val artist: String,
    val mbid: String? = null,
)

/**
 * Encodes and decodes track and artist seeds into URL-safe IDs compatible with Mochy's
 * `ServiceLinkResolver.trackIdOf` (`?i=...`) and `ServiceIntegrationModule` methods.
 */
object TrackIdCodec {
    private const val TRACK_PREFIX = "tfm_t_"
    private const val ARTIST_PREFIX = "tfm_a_"
    private const val SEP = "\u0000"

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encodeTrackId(artist: String, title: String, mbid: String? = null): String {
        val raw = buildString {
            append(artist.trim())
            append(SEP)
            append(title.trim())
            if (!mbid.isNullOrBlank()) {
                append(SEP)
                append(mbid.trim())
            }
        }
        return TRACK_PREFIX + encoder.encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    fun decodeTrackId(id: String): DecodedTrackSeed? {
        if (!id.startsWith(TRACK_PREFIX)) return null
        val decoded = runCatching {
            String(decoder.decode(id.removePrefix(TRACK_PREFIX)), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val parts = decoded.split(SEP)
        if (parts.size < 2) return null
        val artist = parts[0].trim()
        val title = parts[1].trim()
        if (artist.isEmpty() || title.isEmpty()) return null
        val mbid = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        return DecodedTrackSeed(artist = artist, title = title, mbid = mbid)
    }

    fun encodeArtistId(artist: String, mbid: String? = null): String {
        val raw = if (!mbid.isNullOrBlank()) "${artist.trim()}$SEP${mbid.trim()}" else artist.trim()
        return ARTIST_PREFIX + encoder.encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    fun decodeArtistId(id: String): DecodedArtistSeed? {
        if (!id.startsWith(ARTIST_PREFIX)) return null
        val decoded = runCatching {
            String(decoder.decode(id.removePrefix(ARTIST_PREFIX)), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val parts = decoded.split(SEP)
        val artist = parts[0].trim()
        if (artist.isEmpty()) return null
        val mbid = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        return DecodedArtistSeed(artist = artist, mbid = mbid)
    }

    fun buildTrackShareUrl(
        service: TasteService,
        artist: String,
        title: String,
        mbid: String? = null,
    ): String {
        val seedId = encodeTrackId(artist, title, mbid)
        return when (service) {
            TasteService.LISTENBRAINZ -> {
                if (!mbid.isNullOrBlank()) {
                    "https://listenbrainz.org/recording/$mbid?i=$seedId"
                } else {
                    "https://listenbrainz.org/search/?search_term=${urlEncode("$artist $title")}&i=$seedId"
                }
            }
            TasteService.LASTFM -> {
                "https://www.last.fm/music/${urlEncode(artist)}/_/${urlEncode(title)}?i=$seedId"
            }
            TasteService.LIBREFM -> {
                "https://libre.fm/artist/${urlEncode(artist)}/track/${urlEncode(title)}?i=$seedId"
            }
        }
    }

    fun buildArtistShareUrl(service: TasteService, artist: String, mbid: String? = null): String =
        when (service) {
            TasteService.LISTENBRAINZ -> if (!mbid.isNullOrBlank()) "https://listenbrainz.org/artist/$mbid" else "https://listenbrainz.org/search/?search_term=${urlEncode(artist)}"
            TasteService.LASTFM -> "https://www.last.fm/music/${urlEncode(artist)}"
            TasteService.LIBREFM -> "https://libre.fm/artist/${urlEncode(artist)}"
        }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value.trim().ifEmpty { "Unknown" }, Charsets.UTF_8.name()).replace("+", "%20")
}
