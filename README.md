# Talewind

A local-first audiobook player for Android, with a shared Rust core so an iPhone app can reuse it later.

Talewind is derived from [BookPlayer](https://github.com/TortugaPower/BookPlayer) by Tortuga Power and its contributors, and is licensed under the GNU GPL v3 (see `LICENSE`).

## Layout
- `core/`: Rust library (library model, playback state, chapters, bookmarks, sleep timer), exposed to Kotlin via UniFFI.
- `android/`: Kotlin + Jetpack Compose app, Media3 ExoPlayer for playback.

## Roadmap
1. Local player MVP: import, library, playback, chapters, bookmarks, sleep timer.
2. Widgets, Android Auto, Wear OS.
3. Optional cloud sync and in-app purchase (own backend).
4. iPhone app on the same core.
