# Talewind

A local-first audiobook player for Android, with a shared Rust core so an iPhone app can reuse it later.

Talewind is derived from [BookPlayer](https://github.com/TortugaPower/BookPlayer) by Tortuga Power and its contributors, and is licensed under the GNU GPL v3 (see `LICENSE`).

## Layout
- `core/`: Rust library (library model, playback state, chapters, bookmarks, sleep timer, clients for Audiobookshelf, Jellyfin and Plex), exposed to Kotlin via UniFFI.
- `android/`: Kotlin + Jetpack Compose app, Media3 ExoPlayer for playback.

## Cloud storage
Library menu + > *Add a cloud folder* opens Android's own folder picker, so any app that shares its folders there works, without Talewind signing in to anything. Dropbox's own app doesn't share folders, and iCloud has no Android app. [Round Sync](https://roundsync.com) (free) connects to Dropbox, pCloud and others and does share them. Cloud books download when played.

Talewind can also sign in to Dropbox and pCloud itself (*Add a cloud folder*, or the settings) and then shows them as drives in the same picker. It only asks to read, and keeps the sign-in encrypted on the phone. This needs a registration with each service, set in `android/gradle.properties` (`dropboxAppKey`, `pcloudClientId`; neither is secret). Without one, that service isn't offered.

- Dropbox: a scoped app with full access, the scopes `account_info.read`, `files.metadata.read` and `files.content.read`, PKCE allowed, and the redirect address `talewind://dropbox`.
- pCloud: access to all files, *Allow implicit grant* on, and the redirect address `pcloud-oauth://app.talewind`.

## Roadmap
1. Local player: import (files, linked folders that pick up new books, cloud folders, multi-file books), folders, chapters, bookmarks, sleep timer, speed, autoplay. In.
2. Servers: Audiobookshelf, Jellyfin and Plex (browse, stream, two-way progress, Cloudflare Access), background downloads) are in.
3. Manual ordering, shake to resume, listening stats, widgets, Android Auto, Wear OS.
4. Optional cloud sync and in-app purchase (own backend).
5. iPhone app on the same core.

## Building
Requirements: Rust, `cargo install cargo-ndk`, `rustup target add aarch64-linux-android x86_64-linux-android`, Android Studio (SDK 35 + NDK).

- Core tests: `cargo test`
- Android: open `android/` in Android Studio and run. Gradle builds the Rust core with cargo-ndk and generates the Kotlin bindings before each build.
