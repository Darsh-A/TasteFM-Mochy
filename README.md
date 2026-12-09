# MochyFM

A **Home & Algorithm** module pack (`.mochypck`) for [Mochy Music](https://github.com/realidkroo/Mochy-Music) powered by **Last.fm**.

## Features

- **Home & Algorithm Integration (`MadeForYou`, `TopStats`, `History`)**:
  - Attaches to the **Home** block in Mochy's **Settings → Modules → App Graph** so your Home feed, *Inspired by* shelves, *Artists You Might Like*, *Your Last.fm Rotation*, *All-Time Favorites*, and *Daily Discover* are driven by your Last.fm listening history and similarity graph.
- **Next Plays & Queue Recommendations (`Recommendations`, `Radio`)**:
  - Attaches to the **Queue / Up Next** block in Mochy's App Graph, seeding `track.getSimilar` and `artist.getSimilar` from the currently playing track (or your recent scrobbles as a fallback).
- **Lo-fi & Sleep Music Gate (Enabled by Default)**:
  - Automatically excludes lo-fi, chillhop, study beats, sleep music, white/brown/pink noise, rain/nature sounds, ASMR, and meditation tracks from **both** recommendation seeds and suggested Home/Queue tracks.
  - Configurable in the module's options:
    - **Gate Lo-fi & Sleep Music** (toggle, default `true`)
    - **Gate Top Stats & Shelves** (toggle, default `true`)
    - **Additional Gated Tags** (comma-separated extra tags/keywords)

## Setup in Mochy

1. Install `mochyfm.mochypck` in Mochy via **Settings → Modules → Module packs (.mochypck)** (or paste the GitHub repository URL once a release is published).
2. Open the **Last.fm** module settings and enter:
   - **Last.fm Username**
   - **Last.fm API Key** (free read-only key from [last.fm/api/account/create](https://www.last.fm/api/account/create))
3. In **Settings → Modules** (App Graph), drag **Last.fm** to the top of the **Home** and **Queue** blocks.

## Building & Testing

Run the JVM unit tests:

```bash
./gradlew :core:test
```

To build the `.mochypck` pack (requires Android SDK + [mochypck](https://github.com/realidkroo/mochypck)):

```bash
./gradlew :pack:assembleRelease
mochypck compile \
  --spec pack/pack.json \
  --apk pack/build/outputs/apk/release/pack-release-unsigned.apk \
  --out build/mochyfm.mochypck
```
