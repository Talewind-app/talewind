# Talewind

A local-first audiobook player for Android, with a shared Rust core so an iPhone app can reuse it later.

Talewind is derived from [BookPlayer](https://github.com/TortugaPower/BookPlayer) by Tortuga Power and its contributors, and is licensed under the GNU GPL v3 (see `LICENSE`).

## Layout
- `core/`: Rust library (library model, playback state, chapters, bookmarks, sleep timer, clients for Audiobookshelf, Jellyfin and Plex), exposed to Kotlin via UniFFI.
- `android/`: Kotlin + Jetpack Compose app, Media3 ExoPlayer for playback.
- `android/supporter/`: Talewind Supporter, a small paid app. Having it installed unlocks the extras (speeds above 2×, colors, app icons) in Talewind.

## Cloud storage
Library menu + > *Add a cloud folder* opens Android's own folder picker, so any app that shares its folders there works, without Talewind signing in to anything. Dropbox's own app doesn't share folders, and iCloud has no Android app. [Round Sync](https://roundsync.com) (free) connects to Dropbox, pCloud and others and does share them. Cloud books download when played.

## Roadmap
1. Local player: import (files, linked folders that pick up new books, cloud folders, multi-file books), folders, chapters, bookmarks, sleep timer, speed, autoplay. In.
2. Servers: Audiobookshelf, Jellyfin and Plex (browse, stream, two-way progress, Cloudflare Access), background downloads) are in.
3. Manual ordering, shake to resume, listening stats, widgets, Android Auto, Wear OS.
4. Optional cloud sync (own backend).
5. iPhone app on the same core.

## Building
Requirements: Rust, `cargo install cargo-ndk`, `rustup target add aarch64-linux-android x86_64-linux-android`, Android Studio (SDK 35 + NDK).

- Core tests: `cargo test`
- Android: open `android/` in Android Studio and run. Gradle builds the Rust core with cargo-ndk and generates the Kotlin bindings before each build.

## Releasing Talewind Supporter
Talewind trusts the Supporter app only when both are signed with the same key. On Google Play, when you set up app signing for the second app, choose to use the same key as the first one. With a key of its own, buying it would unlock nothing.
