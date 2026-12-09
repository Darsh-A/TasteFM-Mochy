package com.mochyy.mochyfm

import java.net.URLEncoder
import java.util.Base64

/**
 * Encodes and decodes Last.fm track and artist identifiers into stable, URL-safe IDs
 * compatible with Mochy's ServiceLinkResolver and ServiceIntegrationModule contracts.
 */
object TrackIdCodec {
    private const val TRACK_PREFIX = "lfm_t_"
    private const val ARTIST_PREFIX = "lfm_a_"
    private const val SEPARATOR = "\u0000"

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encodeTrackId(artist: String, title: String): String {
        val raw = "${artist.trim()}$SEPARATOR${title.trim()}"
        return TRACK_PREFIX + encoder.encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    fun decodeTrackId(id: String): Pair<String, String>? {
        if (!id.startsWith(TRACK_PREFIX)) return null
        val payload = id.removePrefix(TRACK_PREFIX)
        val decoded = runCatching {
            String(decoder.decode(payload), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val sepIdx = decoded.indexOf(SEPARATOR)
        if (sepIdx <= 0) return null
        val artist = decoded.substring(0, sepIdx).trim()
        val title = decoded.substring(sepIdx + 1).trim()
        if (artist.isEmpty() || title.isEmpty()) return null
        return artist to title
    }

    fun encodeArtistId(artist: String): String =
        ARTIST_PREFIX + encoder.encodeToString(artist.trim().toByteArray(Charsets.UTF_8))

    fun decodeArtistId(id: String): String? {
        if (!id.startsWith(ARTIST_PREFIX)) return null
        val payload = id.removePrefix(ARTIST_PREFIX)
        return runCatching {
            String(decoder.decode(payload), Charsets.UTF_8).trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Builds a canonical Last.fm track URL with `?i=<encodedId>` so that Mochy's
     * `ServiceLinkResolver.trackIdOf(url)` extracts both artist and track title cleanly.
     */
    fun buildTrackShareUrl(artist: String, title: String): String {
        val encodedArtist = urlEncodeSegment(artist.trim().ifEmpty { "Unknown" })
        val encodedTitle = urlEncodeSegment(title.trim().ifEmpty { "Unknown" })
        val seedId = encodeTrackId(artist, title)
        return "https://www.last.fm/music/$encodedArtist/_/$encodedTitle?i=$seedId"
    }

    fun buildArtistShareUrl(artist: String): String =
        "https://www.last.fm/music/${urlEncodeSegment(artist.trim().ifEmpty { "Unknown" })}"

    private fun urlEncodeSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
