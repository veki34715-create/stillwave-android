# Stillwave for Android

Stillwave is a free music player for Android. Search and play songs from YouTube Music, read synced lyrics, save your favourite albums and playlists, and download tracks to listen offline — all in one app, with no ads and no account needed.

## Features

- Search and play songs, albums and artists from YouTube Music
- Full-length playback with automatic link refresh if a stream link expires
- Download songs for offline listening
- Lock-screen and notification player with cover art, progress bar, play/pause, previous/next and 15-second skip
- Synced lyrics that follow the song
- Import your music from Spotify and YouTube playlists
- Radio stations and song recommendations based on what you play
- Dark theme designed for one-handed use

## Install

1. Download the latest `stillwave.apk` from the [Releases](../../releases) page.
2. On your phone, open the file. If your phone asks, allow installing apps from your browser or files (Settings > Apps > Special access > Install unknown apps).
3. Open Stillwave and start listening.

No YouTube Music app or account is required, and the phone does not need to be rooted.

## Requirements

- Android 8.0 (Oreo) or newer
- An internet connection for streaming and search (downloads work offline)

## Build it yourself

The project builds with Android Studio or the Gradle wrapper:

```sh
./gradlew assembleRelease
```

The release build signs with the keystore described in `keystore.properties` (not included in the repo).

## Notes

- Playback uses a small built-in web server that resolves song streams and serves audio to the player.
- Your library, downloads and settings are stored on your phone only.
