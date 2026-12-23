# Talewind

A local-first audiobook player for Android, with a shared Rust core so an iPhone app can reuse it later.

Talewind is derived from [BookPlayer](https://github.com/TortugaPower/BookPlayer) by Tortuga Power and its contributors, and is licensed under the GNU GPL v3 (see `LICENSE`).

## Layout
- `core/`: Rust library (library model, playback state, chapters, bookmarks, sleep timer, clients for Audiobookshelf, Jellyfin and Plex), exposed to Kotlin via UniFFI.
- `android/`: Kotlin + Jetpack Compose app, Media3 ExoPlayer for playback.

## Roadmap
1. Local player: import (files, folders, multi-file books), folders, chapters, bookmarks, sleep timer, speed, autoplay. In.
2. Servers: Audiobookshelf, Jellyfin and Plex (browse, stream, two-way progress, Cloudflare Access) are in; offline downloads come next.
3. Manual ordering, shake to resume, listening stats, widgets, Android Auto, Wear OS.
4. Optional cloud sync and in-app purchase (own backend).
5. iPhone app on the same core.

## Building
Requirements: Rust, `cargo install cargo-ndk`, `rustup target add aarch64-linux-android x86_64-linux-android`, Android Studio (SDK 35 + NDK).

- Core tests: `cargo test`
- Android: open `android/` in Android Studio and run. Gradle builds the Rust core with cargo-ndk and generates the Kotlin bindings before each build.
