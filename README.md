# TasteFM

A scrobble-driven recommendation and Up Next radio pack (`.mochypck`) supporting **ListenBrainz** (no API key required), **Last.fm**, and **Libre.fm**, with built-in **Lo-fi & Sleep music gating**.

## Supported Services

- **ListenBrainz (Default — No API Key Needed)**: Uses your public ListenBrainz username for recent listens, top tracks/artists, collaborative-filtering recommendations, and similar-recording radio.
- **Last.fm**: Uses your Last.fm username and API key (`user.gettoptracks`, `user.gettopartists`, `user.getrecenttracks`, `track.getsimilar`, `artist.getsimilar`, community tags).
- **Libre.fm**: Uses your Libre.fm username via its Audioscrobbler 2.0 endpoint.

## Lo-fi & Sleep Music Gate (On by Default)

- **Gate Lo-fi & Sleep Music** (default `true`): Excludes lo-fi, chillhop, study beats, sleep music, white/brown/pink noise, rain/nature sounds, ASMR, and meditation tracks from both recommendation seeds and suggested Home/Queue tracks.
- **Gate Top Stats & Shelves** (default `true`): Applies the same gate to Rotation, Favorites, and personalized shelves.
- **Additional Gated Tags**: Optional comma-separated extra tags or keywords to exclude.

## Setup

1. Add `tastefm.mochypck` from [Releases](https://github.com/Darsh-A/TasteFM-Mochy/releases) (or paste `https://github.com/Darsh-A/TasteFM-Mochy` under **Settings → Modules → Module packs (.mochypck)**).
2. Open **TasteFM** settings, pick your **Service** (`ListenBrainz`, `Last.fm`, or `Libre.fm`), and enter your **Username** (and **API Key** if using Last.fm).
3. Drag **TasteFM** to the top of the **Home** and **Queue** blocks in **Settings → Modules**.

## Building & Testing

```bash
./gradlew :core:test
```
